package dev.prisma.ac.listener;

import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.netty.buffer.ByteBufHelper;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.User;
import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.Settings;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.util.Clock;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Packet limiter: the anti-crash protection.
 *
 * A modified client can send thousands of inventory clicks, books, signs,
 * plugin messages or completion requests in a single second: each one costs
 * work on the main thread, and a single client is enough to bring down
 * everyone's TPS. Here they are counted BEFORE they reach the server (on the
 * network thread, lowest priority: we look first):
 * <ul>
 *   <li><b>all packets</b>: above an average of {@code maxPerSecond} over the
 *       last {@code averageSeconds} seconds the player is kicked (the same
 *       limit Paper has on its own: Spigot doesn't have it);</li>
 *   <li><b>per type</b> (clicks, books, signs, plugin messages, completion,
 *       recipes, anvil, buttons, pick block, creative): those above the
 *       per-second limit are dropped; above {@code kickFactor} times the limit
 *       it is a flood and the player is kicked;</li>
 *   <li><b>oversized creative items</b> (huge NBT, the "book ban"): above
 *       {@code creativeMaxBytes} the packet is dropped.</li>
 * </ul>
 * The limits are wide: a real player, even with Mouse Tweaks or with lag
 * that bunches packets together, doesn't even come close. Once kicked, a
 * player sends nothing more: everything that arrives afterwards is dropped,
 * even if the main thread is slow to close the connection.
 *
 * The protection stays active even with exemptions, zones and silent mode:
 * it does not judge, it blocks packets that no normal client sends. It is
 * turned off with {@code checks.packetlimit.enabled: false}.
 */
public final class PacketLimiter extends PacketListenerAbstract implements Listener {

    private static final String CHECK = "packetlimit";

    /** What to do with a packet. */
    public enum Verdict { PASS, REPORT, BLOCK, KICK }

    /** The limits in use (from the config, reread at most once per second). */
    public static final class Limits {
        public double maxPerSecond = 500.0;
        public int averageSeconds = 7;
        public boolean kick = true;
        public double kickFactor = 4.0;
        public int creativeMaxBytes = 65_536;
        public final Map<String, Double> perSecond = new HashMap<>();

        public Limits() {
            perSecond.put("click", 100.0);
            perSecond.put("button", 20.0);
            perSecond.put("payload", 100.0);
            // 0.12.1: 60 (was 15). The vanilla client asks for suggestions on every change to a command's text:
            // typing fast, holding down an arrow key in the chat history or deleting repeatedly, it sends
            // about 30 per second (false positive reported on 09/10). Tab exploits send thousands.
            perSecond.put("tab", 60.0);
            perSecond.put("book", 4.0);
            perSecond.put("sign", 5.0);
            perSecond.put("creative", 60.0);
            perSecond.put("recipe", 20.0);
            perSecond.put("name", 30.0);
            perSecond.put("pick", 30.0);
        }

        /** The config keys for each type. */
        static final Map<String, String> KEYS = Map.of(
                "click", "clickPerSecond", "button", "buttonPerSecond", "payload", "payloadPerSecond",
                "tab", "tabCompletePerSecond", "book", "bookPerSecond", "sign", "signPerSecond",
                "creative", "creativePerSecond", "recipe", "recipePerSecond", "name", "anvilPerSecond",
                "pick", "pickPerSecond");

        static Limits from(Settings s) {
            Limits l = new Limits();
            // 0.12.1: at least 100 per second. A vanilla client sends 40-60 (movement, tick end, ping):
            // with 0 or just a few, the kick hit everyone on their first packet.
            l.maxPerSecond = Math.max(100.0, s.getCheckValue(CHECK, "maxPerSecond", l.maxPerSecond));
            l.averageSeconds = (int) Math.max(1, Math.min(30, s.getCheckValue(CHECK, "averageSeconds", 7)));
            l.kick = s.getCheckValue(CHECK, "kick", 1.0) >= 0.5;
            l.kickFactor = Math.max(1.0, s.getCheckValue(CHECK, "kickFactor", l.kickFactor));
            // 0.12.1: 0 or less = no limit, like the per-type limits (before, it dropped every creative item)
            int creativeMax = (int) s.getCheckValue(CHECK, "creativeMaxBytes", l.creativeMaxBytes);
            l.creativeMaxBytes = creativeMax <= 0 ? Integer.MAX_VALUE : creativeMax;
            for (Map.Entry<String, String> e : KEYS.entrySet()) {
                l.perSecond.put(e.getKey(), s.getCheckValue(CHECK, e.getValue(), l.perSecond.get(e.getKey())));
            }
            return l;
        }
    }

    /** Rolling per-second sum. */
    public static final class Window {
        private final long[] seconds;
        private final int[] counts;

        public Window(int size) {
            this.seconds = new long[size];
            this.counts = new int[size];
            Arrays.fill(seconds, Long.MIN_VALUE);
        }

        /** +1 in second {@code second}; the sum of the last {@code span} seconds, this one included. */
        public int add(long second, int span) {
            int n = counts.length;
            int i = (int) Math.floorMod(second, (long) n);
            if (seconds[i] != second) {
                seconds[i] = second;
                counts[i] = 0;
            }
            counts[i]++;
            int s = Math.min(span, n);
            int sum = 0;
            for (int j = 0; j < n; j++) {
                long at = seconds[j];
                if (at != Long.MIN_VALUE && at <= second && second - at < s) {
                    sum += counts[j];
                }
            }
            return sum;
        }
    }

    /** A player's state. Only their network thread touches it (a channel's packets arrive in order). */
    public static final class State {
        final Window all = new Window(30);
        final Map<String, long[]> perType = new HashMap<>();
        volatile boolean closed;
        volatile long lastSeen;
    }

    /**
     * The verdict on a packet: the pure part, tested by the bench.
     * {@code kind} null = type without its own limit (it only counts toward the total).
     * The reason goes in {@code why}, if it does not pass.
     */
    public static Verdict judge(State state, String kind, int bytes, long nowMs, Limits limits, StringBuilder why) {
        if (state.closed) {
            return Verdict.BLOCK;
        }
        long second = Math.floorDiv(nowMs, 1000L);
        int total = state.all.add(second, limits.averageSeconds);
        double budget = limits.maxPerSecond * limits.averageSeconds;
        if (total > budget) {
            why.append(total).append(dev.prisma.ac.gui.Lang.t(" pacchetti in ", " packets in ")).append(limits.averageSeconds).append(dev.prisma.ac.gui.Lang.t(" s (limite ", " s (limit "))
                    .append((long) budget).append(")");
            if (limits.kick) {
                state.closed = true;
                return Verdict.KICK;
            }
            return Verdict.REPORT;
        }
        if (kind == null) {
            return Verdict.PASS;
        }
        if (kind.equals("creative") && bytes > limits.creativeMaxBytes) {
            why.append(dev.prisma.ac.gui.Lang.t("oggetto della creativa di ", "creative item of ")).append(bytes / 1024).append(dev.prisma.ac.gui.Lang.t(" KB (limite ", " KB (limit "))
                    .append(limits.creativeMaxBytes / 1024).append(" KB)");
            return Verdict.BLOCK;
        }
        Double limit = limits.perSecond.get(kind);
        if (limit == null || limit <= 0) {
            return Verdict.PASS;
        }
        long[] counter = state.perType.computeIfAbsent(kind, k -> new long[]{Long.MIN_VALUE, 0});
        if (counter[0] != second) {
            counter[0] = second;
            counter[1] = 0;
        }
        counter[1]++;
        if (counter[1] > limit * limits.kickFactor && limits.kick) {
            why.append(counter[1]).append(dev.prisma.ac.gui.Lang.t(" pacchetti '", " packets '")).append(label(kind)).append(dev.prisma.ac.gui.Lang.t("' in un secondo (limite ", "' in one second (limit "))
                    .append(limit.longValue()).append(")");
            state.closed = true;
            return Verdict.KICK;
        }
        if (counter[1] > limit) {
            why.append(dev.prisma.ac.gui.Lang.t("troppi pacchetti '", "too many packets '")).append(label(kind)).append("': ").append(counter[1])
                    .append(dev.prisma.ac.gui.Lang.t(" in un secondo (limite ", " in one second (limit ")).append(limit.longValue()).append(")");
            return Verdict.BLOCK;
        }
        return Verdict.PASS;
    }

    /** The limit type of a packet, or null. */
    public static String kindOf(PacketTypeCommon type) {
        if (type == PacketType.Play.Client.CLICK_WINDOW) {
            return "click";
        } else if (type == PacketType.Play.Client.CLICK_WINDOW_BUTTON) {
            return "button";
        } else if (type == PacketType.Play.Client.PLUGIN_MESSAGE) {
            return "payload";
        } else if (type == PacketType.Play.Client.TAB_COMPLETE) {
            return "tab";
        } else if (type == PacketType.Play.Client.EDIT_BOOK) {
            return "book";
        } else if (type == PacketType.Play.Client.UPDATE_SIGN) {
            return "sign";
        } else if (type == PacketType.Play.Client.CREATIVE_INVENTORY_ACTION) {
            return "creative";
        } else if (type == PacketType.Play.Client.CRAFT_RECIPE_REQUEST) {
            return "recipe";
        } else if (type == PacketType.Play.Client.NAME_ITEM) {
            return "name";
        } else if (type == PacketType.Play.Client.PICK_ITEM || type == PacketType.Play.Client.PICK_ITEM_FROM_BLOCK
                || type == PacketType.Play.Client.PICK_ITEM_FROM_ENTITY) {
            return "pick";
        }
        return null;
    }

    static String label(String kind) {
        switch (kind) {
            case "click": return dev.prisma.ac.gui.Lang.t("click nell'inventario", "inventory click");
            case "button": return dev.prisma.ac.gui.Lang.t("pulsanti dei blocchi", "block buttons");
            case "payload": return dev.prisma.ac.gui.Lang.t("messaggi dei plugin", "plugin messages");
            case "tab": return dev.prisma.ac.gui.Lang.t("completamento comandi", "command completion");
            case "book": return dev.prisma.ac.gui.Lang.t("libri", "books");
            case "sign": return dev.prisma.ac.gui.Lang.t("cartelli", "signs");
            case "creative": return dev.prisma.ac.gui.Lang.t("oggetti della creativa", "creative items");
            case "recipe": return dev.prisma.ac.gui.Lang.t("ricette", "recipes");
            case "name": return dev.prisma.ac.gui.Lang.t("nome all'incudine", "anvil name");
            case "pick": return "pick block";
            default: return kind;
        }
    }

    // ------------------------------------------------------------------

    private final PrismaPlugin plugin;
    private final Map<UUID, State> states = new ConcurrentHashMap<>();
    private volatile Limits limits = new Limits();
    private volatile long limitsAt;

    public PacketLimiter(PrismaPlugin plugin) {
        super(PacketListenerPriority.LOWEST);
        this.plugin = plugin;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        User user = event.getUser();
        UUID uuid = user == null ? null : user.getUUID();
        if (uuid == null) {
            return;
        }
        Settings settings = plugin.getSettings();
        if (!settings.isCheckEnabled(CHECK)) {
            return;
        }
        State state = states.computeIfAbsent(uuid, k -> new State());
        if (state.closed) {
            event.setCancelled(true);
            return;
        }
        long now = Clock.millis();
        state.lastSeen = now;
        if (now - limitsAt > 1000L) {
            limits = Limits.from(settings);
            limitsAt = now;
        }
        String kind = kindOf(event.getPacketType());
        int bytes = 0;
        if ("creative".equals(kind)) {
            try {
                bytes = ByteBufHelper.readableBytes(event.getByteBuf());
            } catch (Throwable ignored) {
                bytes = 0;
            }
        }
        StringBuilder why = new StringBuilder();
        Verdict verdict = judge(state, kind, bytes, now, limits, why);
        if (verdict == Verdict.PASS) {
            return;
        }
        PlayerData data = plugin.getDataManager().get(uuid);
        String name = data != null ? data.getName() : user.getName();
        if (verdict == Verdict.BLOCK || verdict == Verdict.KICK) {
            event.setCancelled(true);
        }
        if (verdict == Verdict.KICK) {
            kick(user, uuid, name, why.toString());
        }
        if (data != null) {
            String prefix = verdict == Verdict.KICK ? dev.prisma.ac.gui.Lang.t("espulso: ", "kicked: ") : verdict == Verdict.BLOCK ? dev.prisma.ac.gui.Lang.t("bloccato: ", "blocked: ") : "";
            data.getPacketLimitCheck().report(kind == null ? "totale" : kind, prefix + why);
        }
    }

    /** Out at once: from the main thread with the message, and if the main thread is stuck the connection is closed. */
    private void kick(User user, UUID uuid, String name, String why) {
        plugin.getLogger().warning("[anti-crash] " + name + dev.prisma.ac.gui.Lang.t(" espulso: ", " kicked: ") + why);
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player player = Bukkit.getPlayer(uuid);
            if (player != null) {
                player.kickPlayer(dev.prisma.ac.gui.Lang.t("Troppi pacchetti (protezione anti-crash)", "Too many packets (anti-crash protection)"));
            }
        });
        CompletableFuture.delayedExecutor(3, TimeUnit.SECONDS).execute(() -> {
            try {
                user.closeConnection();
            } catch (Throwable ignored) {
                // already closed
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        states.remove(event.getPlayer().getUniqueId());
    }

    /** Main thread, every minute: those who disconnected before joining (no quit event). */
    public void prune() {
        long now = Clock.millis();
        states.entrySet().removeIf(e -> now - e.getValue().lastSeen > 60_000L && Bukkit.getPlayer(e.getKey()) == null);
    }
}
