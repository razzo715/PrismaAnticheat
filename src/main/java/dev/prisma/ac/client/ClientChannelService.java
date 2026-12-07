package dev.prisma.ac.client;

import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.configuration.client.WrapperConfigClientPluginMessage;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPluginMessage;
import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.log.DataFiles;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 0.12.1: client brands and channels, from observation to rules.
 *
 * <ol>
 *   <li><b>Observe</b> ({@code mode: observe}, the default): for every join, {@code channels.log} records the
 *       brand, the registered channels and the sequence of custom packets (configuration and play phase), and the
 *       combinations are counted ({@code /prisma channels}). The rules run anyway, but only write "would
 *       have flagged": after a week you know what the server's clients really send, and you
 *       decide based on the data.</li>
 *   <li><b>Alert</b> ({@code mode: alert}): the strong and medium rules (and the weak ones with {@code strict})
 *       send a warning to staff, never a violation: spoofing the brand is not cheating. Whoever triggers a strong
 *       rule joins the watched players ({@code watch}): recording and test bot at the next fight.</li>
 * </ol>
 * The decision is made once, {@code decideSeconds} after the end of configuration (like AntiSpoof): brand and
 * channels arrive at different moments. The cross-check with modcheck is done once the sign has finished; changes
 * in mid-game only in strict mode. Bedrock excluded (except those faking Bedrock, with Floodgate). No IP addresses
 * in the log.
 */
public final class ClientChannelService extends PacketListenerAbstract implements Listener {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());
    private static final long LOG_MAX_BYTES = 5L * 1024 * 1024;
    /** Connections that never get in (bots kicked during configuration): forgotten after a while. */
    private static final long ORPHAN_MS = 120_000L;

    public enum Mode {
        OFF, OBSERVE, ALERT;

        /** client-brand.mode, also with the values of older builds (osserva, avvisa, spento); observe otherwise. */
        public static Mode parse(String raw) {
            return switch (raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT)) {
                case "alert", "avvisa" -> ALERT;
                case "off", "spento" -> OFF;
                default -> OBSERVE;
            };
        }
    }

    /** Per player: when they joined, what has already triggered. */
    private static final class Tracked {
        final long joinedAt;
        boolean modcheckDone;
        final Set<String> fired = new TreeSet<>();
        final List<SpoofRules.Finding> findings = new ArrayList<>(2);
        String modcheck;

        Tracked(long joinedAt) {
            this.joinedAt = joinedAt;
        }
    }

    private final PrismaPlugin plugin;
    private final Map<UUID, ChannelSession> sessions = new ConcurrentHashMap<>();
    private final Map<UUID, Tracked> tracked = new ConcurrentHashMap<>();
    /** combination "brand | channels" -> joins; rule -> times (statistics, /prisma canali) */
    private final Map<String, Integer> combos = new ConcurrentHashMap<>();
    private final Map<String, Integer> ruleCounts = new ConcurrentHashMap<>();
    private volatile String statsSince;
    private final File logFile;
    private final File statsFile;
    private final Object logLock = new Object();
    private boolean proxy;

    private volatile SpoofRules rules = new SpoofRules();
    private volatile Mode mode = Mode.OBSERVE;
    private volatile boolean log = true;
    private volatile boolean watch = true;
    private volatile long decideMs = 2000L;

    public ClientChannelService(PrismaPlugin plugin) {
        super(PacketListenerPriority.MONITOR);
        this.plugin = plugin;
        this.logFile = new File(plugin.getDataFolder(), DataFiles.CHANNELS_LOG);
        this.statsFile = DataFiles.pick(plugin.getDataFolder(), DataFiles.CHANNEL_STATS);
    }

    public void load(FileConfiguration config) {
        ConfigurationSection section = config.getConfigurationSection("client-brand");
        SpoofRules fresh = SpoofRules.from(section);
        for (String error : fresh.getErrors()) {
            plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("[canali] espressione non valida in client-brand: ", "[canali] invalid expression in client-brand: ") + error);
        }
        rules = fresh;
        mode = Mode.parse(section == null ? null : section.getString("mode", "observe"));
        log = section == null || section.getBoolean("log", true);
        watch = section == null || section.getBoolean("watch", true);
        decideMs = (long) (Math.max(0.5, Math.min(10.0, section == null ? 2.0 : section.getDouble("decideSeconds", 2.0)))
                * 1000.0);
        dev.prisma.ac.compat.Floodgate.reset();
    }

    public void enable() {
        proxy = dev.prisma.ac.compat.BukkitProxy.behindProxy();
        loadStats();
        Bukkit.getPluginManager().registerEvents(this, plugin);
        com.github.retrooper.packetevents.PacketEvents.getAPI().getEventManager().registerListener(this);
        long now = System.currentTimeMillis();
        for (Player p : Bukkit.getOnlinePlayers()) {
            // hot reload: those already online do not resend brand and channels, they are not judged
            tracked.put(p.getUniqueId(), new Tracked(now));
            ChannelSession s = sessions.computeIfAbsent(p.getUniqueId(), k -> new ChannelSession(now));
            s.decide();
        }
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 10L, 10L);
        Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, this::saveStats, 6000L, 6000L);
    }

    public void disable() {
        saveStats();
    }

    public Mode getMode() {
        return mode;
    }

    // =====================================================================
    //  network thread
    // =====================================================================

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (mode == Mode.OFF) {
            return;
        }
        try {
            String phase;
            String channel;
            byte[] data;
            if (event.getPacketType() == PacketType.Configuration.Client.PLUGIN_MESSAGE) {
                WrapperConfigClientPluginMessage w = new WrapperConfigClientPluginMessage(event);
                phase = ChannelSession.CONFIG;
                channel = w.getChannelName();
                data = w.getData();
            } else if (event.getPacketType() == PacketType.Play.Client.PLUGIN_MESSAGE) {
                WrapperPlayClientPluginMessage w = new WrapperPlayClientPluginMessage(event);
                phase = ChannelSession.PLAY;
                channel = w.getChannelName();
                data = w.getData();
            } else if (event.getPacketType() == PacketType.Configuration.Client.CONFIGURATION_END_ACK) {
                UUID uuid = event.getUser() == null ? null : event.getUser().getUUID();
                if (uuid != null) {
                    session(uuid).configEnd(System.currentTimeMillis());
                }
                return;
            } else {
                return;
            }
            UUID uuid = event.getUser() == null ? null : event.getUser().getUUID();
            if (uuid == null || channel == null) {
                return;
            }
            record(session(uuid), phase, channel, data, System.currentTimeMillis());
        } catch (RuntimeException ignored) {
            // a weird packet must not break anything
        }
    }

    /** A custom packet in the session (the bench also goes through here with the real bytes). */
    public static void record(ChannelSession s, String phase, String channel, byte[] data, long now) {
        String name = Payloads.clean(channel);
        switch (Payloads.kind(channel)) {
            case BRAND -> s.brand(phase, Payloads.readString(data), now);
            case REGISTER -> s.register(phase, name, Payloads.splitChannels(data), now);
            case UNREGISTER -> s.unregister(phase, name, Payloads.splitChannels(data), now);
            case COMMON_REGISTER -> {
                List<String> list = Payloads.commonRegister(data);
                s.register(phase, name, list != null ? list : Payloads.splitChannels(data), now);
            }
            default -> s.other(phase, name, data == null ? 0 : data.length, now);
        }
    }

    private ChannelSession session(UUID uuid) {
        return sessions.computeIfAbsent(uuid, k -> new ChannelSession(System.currentTimeMillis()));
    }

    // =====================================================================
    //  main thread
    // =====================================================================

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        long now = System.currentTimeMillis();
        tracked.put(uuid, new Tracked(now));
        sessions.computeIfAbsent(uuid, k -> new ChannelSession(now));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        tracked.remove(uuid);
        sessions.remove(uuid);
    }

    /** Every half second: the decisions, the cross-check with modcheck, the changes (strict). */
    private void tick() {
        if (mode == Mode.OFF) {
            return;
        }
        long now = System.currentTimeMillis();
        SpoofRules r = rules;
        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID uuid = player.getUniqueId();
            Tracked t = tracked.get(uuid);
            ChannelSession s = sessions.get(uuid);
            if (t == null || s == null) {
                continue;
            }
            SpoofRules.Context ctx = context(uuid);
            if (!s.isDecided()) {
                long from = Math.max(t.joinedAt, s.getConfigEndAt());
                if (now - from < decideMs) {
                    continue;
                }
                s.decide();
                List<SpoofRules.Finding> found = r.evaluate(s, ctx);
                count(s, r);
                act(player, t, found);
                writeSession(player, s, ctx, found);
                continue;
            }
            if (!t.modcheckDone && plugin.getModCheck() != null) {
                SpoofRules.ModcheckView view = plugin.getModCheck().outcome(uuid);
                if (view != null) {
                    t.modcheckDone = true;
                    t.modcheck = view.anything() ? view.describe() : dev.prisma.ac.gui.Lang.t("niente", "none");
                    SpoofRules.Finding f = r.evaluateModcheck(s, view, ctx);
                    if (f != null) {
                        act(player, t, List.of(f));
                    }
                    writeLine(player, "modcheck: " + t.modcheck + (f == null ? "" : " -> " + verb() + f));
                }
            }
            SpoofRules.Finding change = r.evaluateChanges(s, ctx);
            if (change != null && !t.fired.contains(change.rule)) {
                act(player, t, List.of(change));
                writeLine(player, dev.prisma.ac.gui.Lang.t("dopo l'ingresso: ", "after joining: ") + verb() + change);
            }
        }
        // connections that never got in (configuration interrupted): removed
        sessions.entrySet().removeIf(e -> !tracked.containsKey(e.getKey())
                && now - e.getValue().getFirstAt() > ORPHAN_MS);
    }

    private SpoofRules.Context context(UUID uuid) {
        SpoofRules.Context ctx = new SpoofRules.Context();
        ctx.bedrockUuid = uuid.getMostSignificantBits() == 0L;
        ctx.floodgate = ctx.bedrockUuid ? dev.prisma.ac.compat.Floodgate.isFloodgatePlayer(uuid) : null;
        return ctx;
    }

    private String verb() {
        return mode == Mode.ALERT ? dev.prisma.ac.gui.Lang.t("segnalato ", "flagged ") : dev.prisma.ac.gui.Lang.t("avrebbe segnalato ", "would have flagged ");
    }

    /** The verdicts: always counted; warnings and watching only in alert mode. */
    private void act(Player player, Tracked t, List<SpoofRules.Finding> found) {
        for (SpoofRules.Finding f : found) {
            if (!t.fired.add(f.rule)) {
                continue;
            }
            t.findings.add(f);
            ruleCounts.merge(f.rule, 1, Integer::sum);
            if (mode != Mode.ALERT) {
                continue;
            }
            PlayerData data = plugin.getDataManager() == null ? null : plugin.getDataManager().get(player.getUniqueId());
            if (data != null) {
                plugin.sendNotice(data, "Brand " + f.rule, f.text);
            }
            if (watch && f.strength == SpoofRules.Strength.FORTE && plugin.getStaff() != null
                    && !player.hasPermission("prisma.bypass")) {
                dev.prisma.ac.staff.Watchlist wl = plugin.getStaff().getWatchlist();
                if (wl.isEnabled() && !wl.isWatched(player.getUniqueId()) && !wl.isDismissed(player.getUniqueId())) {
                    wl.add(player.getName(), "PrismaAC", dev.prisma.ac.gui.Lang.t("brand e canali: ", "brand and channels: ") + f.rule);
                }
            }
        }
    }

    // =====================================================================
    //  statistics
    // =====================================================================

    private void count(ChannelSession s, SpoofRules r) {
        String brand = s.getBrand() == null ? dev.prisma.ac.gui.Lang.t("(nessun brand)", "(no brand)") : s.getBrand();
        TreeSet<String> sorted = new TreeSet<>(s.channels(r::ignored));
        String key = brand + " | " + (sorted.isEmpty() ? dev.prisma.ac.gui.Lang.t("(nessun canale)", "(no channels)") : String.join(" ", sorted));
        if (key.length() > 400) {
            key = key.substring(0, 400) + "...";
        }
        if (combos.size() < 2000 || combos.containsKey(key)) {
            combos.merge(key, 1, Integer::sum);
        }
    }

    /** /prisma canali: the most seen combinations and the rules. */
    public List<String> statsLines() {
        List<String> out = new ArrayList<>();
        out.add(dev.prisma.ac.gui.Lang.t("&7Brand e canali, modalita' &f", "&7Brand and channels, mode &f") + mode.name().toLowerCase(Locale.ROOT)
                + (mode == Mode.OBSERVE ? dev.prisma.ac.gui.Lang.t(" &8(le regole contano, nessun avviso)", " &8(rules are counted, no alerts)") : "")
                + (proxy ? dev.prisma.ac.gui.Lang.t(" &e(dietro un proxy)", " &e(behind a proxy)") : "") + dev.prisma.ac.gui.Lang.t(" &8- dal ", " &8- since ") + (statsSince == null ? "?" : statsSince));
        List<Map.Entry<String, Integer>> list = new ArrayList<>(combos.entrySet());
        list.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        int total = 0;
        for (Map.Entry<String, Integer> e : list) {
            total += e.getValue();
        }
        out.add(dev.prisma.ac.gui.Lang.t("&7Ingressi: &f", "&7Joins: &f") + total + dev.prisma.ac.gui.Lang.t(" &7combinazioni diverse: &f", " &7distinct combinations: &f") + list.size());
        for (int i = 0; i < Math.min(15, list.size()); i++) {
            out.add("&f" + list.get(i).getValue() + "x &7" + list.get(i).getKey());
        }
        if (ruleCounts.isEmpty()) {
            out.add(dev.prisma.ac.gui.Lang.t("&7Regole: &fnessuna e' scattata", "&7Rules: &fnone triggered"));
        } else {
            StringBuilder sb = new StringBuilder(dev.prisma.ac.gui.Lang.t("&7Regole", "&7Rules") + (mode == Mode.ALERT ? "" : dev.prisma.ac.gui.Lang.t(" (avrebbero segnalato)", " (would have flagged)")) + ": ");
            ruleCounts.forEach((k, v) -> sb.append("&f").append(k).append(" &7").append(v).append("  "));
            out.add(sb.toString().trim());
        }
        out.add(dev.prisma.ac.gui.Lang.t("&8Dettaglio di un giocatore: /prisma canali <giocatore>; tutto in ", "&8Details for one player: /prisma channels <player>; everything in ") + DataFiles.CHANNELS_LOG);
        return out;
    }

    /** /prisma channels &lt;player&gt;: everything, sequence included (it can be copied into the bench). */
    public List<String> playerLines(UUID uuid) {
        ChannelSession s = sessions.get(uuid);
        Tracked t = tracked.get(uuid);
        List<String> out = new ArrayList<>();
        if (s == null) {
            out.add(dev.prisma.ac.gui.Lang.t("&7Nessun pacchetto custom registrato per questo giocatore.", "&7No custom packets recorded for this player."));
            return out;
        }
        out.addAll(infoLines(uuid));
        if (!s.getChanges().isEmpty()) {
            out.add(dev.prisma.ac.gui.Lang.t("&7Cambi dopo l'ingresso: &f", "&7Changes after joining: &f") + String.join("; ", s.getChanges()));
        }
        out.add(dev.prisma.ac.gui.Lang.t("&7Sequenza (formato del banco, src/banco/canali):", "&7Sequence (bench format, src/banco/canali):"));
        for (String line : s.getSequence()) {
            out.add("&8  " + line);
        }
        if (t != null && t.modcheck != null) {
            out.add("&8  # modcheck: " + t.modcheck);
        }
        return out;
    }

    /** The lines for /prisma info. */
    public List<String> infoLines(UUID uuid) {
        List<String> out = new ArrayList<>(2);
        ChannelSession s = sessions.get(uuid);
        if (s == null) {
            return out;
        }
        List<String> channels = s.channels(rules::ignored);
        String brand = s.getBrand();
        out.add("&7Brand: &f" + (brand == null ? dev.prisma.ac.gui.Lang.t("nessuno", "none") : brand)
                + (s.getBrands().size() > 1 ? dev.prisma.ac.gui.Lang.t(" &8(prima: ", " &8(earlier: ") + String.join(", ", s.getBrands()) + ")" : "")
                + dev.prisma.ac.gui.Lang.t(" &7canali: &f", " &7channels: &f") + channels.size()
                + (channels.isEmpty() ? "" : " &8(" + shorten(String.join(", ", channels), 200) + ")"));
        Tracked t = tracked.get(uuid);
        String verdict;
        if (!s.isDecided()) {
            verdict = dev.prisma.ac.gui.Lang.t("&7in attesa (si decide ", "&7pending (decided ") + (decideMs / 1000.0) + dev.prisma.ac.gui.Lang.t(" s dopo l'ingresso)", " s after joining)");
        } else if (t == null || t.findings.isEmpty()) {
            verdict = dev.prisma.ac.gui.Lang.t("&anessuna regola", "&ano rules");
        } else {
            List<String> parts = new ArrayList<>();
            for (SpoofRules.Finding f : t.findings) {
                parts.add(f.rule);
            }
            verdict = (mode == Mode.ALERT ? "&e" : dev.prisma.ac.gui.Lang.t("&7avrebbe segnalato: &e", "&7would have flagged: &e")) + String.join(", ", parts);
        }
        out.add(dev.prisma.ac.gui.Lang.t("&7Brand e canali: ", "&7Brand and channels: ") + verdict + (mode == Mode.OBSERVE ? dev.prisma.ac.gui.Lang.t(" &8(modalita' observe)", " &8(observe mode)") : ""));
        return out;
    }

    public void resetStats() {
        combos.clear();
        ruleCounts.clear();
        statsSince = TIME.format(Instant.now());
        Bukkit.getScheduler().runTaskAsynchronously(plugin, this::saveStats);
    }

    private void loadStats() {
        statsSince = TIME.format(Instant.now());
        if (!statsFile.isFile()) {
            return;
        }
        try {
            for (String line : Files.readAllLines(statsFile.toPath(), StandardCharsets.UTF_8)) {
                // "# dal " and "regola": the same file written in Italian by older builds
                if (line.startsWith("# since ") || line.startsWith("# dal ")) {
                    statsSince = line.substring(line.indexOf(' ', 2) + 1).trim();
                    continue;
                }
                String[] parts = line.split("\t", 3);
                if (parts.length < 3) {
                    continue;
                }
                int n = Integer.parseInt(parts[0].trim());
                (parts[1].equals("rule") || parts[1].equals("regola") ? ruleCounts : combos).put(parts[2], n);
            }
        } catch (IOException | RuntimeException broken) {
            plugin.getLogger().warning("[canali] " + statsFile.getName() + dev.prisma.ac.gui.Lang.t(" illeggibile: si riparte da zero", " unreadable: starting from zero"));
        }
    }

    private void saveStats() {
        List<String> lines = new ArrayList<>();
        lines.add("# since " + statsSince);
        lines.add("# joins<TAB>kind<TAB>brand | channels (written by PrismaAC, /prisma channels)");
        new LinkedHashMap<>(combos).forEach((k, v) -> lines.add(v + "\tcombo\t" + k));
        new LinkedHashMap<>(ruleCounts).forEach((k, v) -> lines.add(v + "\trule\t" + k));
        try {
            Files.createDirectories(statsFile.getParentFile().toPath());
            Files.write(statsFile.toPath(), lines, StandardCharsets.UTF_8);
        } catch (IOException broken) {
            plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("[canali] non riesco a scrivere ", "[canali] cannot write ") + statsFile.getName() + ": " + broken);
        }
    }

    // =====================================================================
    //  log (channels.log): never IP addresses
    // =====================================================================

    private void writeSession(Player player, ChannelSession s, SpoofRules.Context ctx, List<SpoofRules.Finding> found) {
        if (!log) {
            return;
        }
        PlayerData data = plugin.getDataManager() == null ? null : plugin.getDataManager().get(player.getUniqueId());
        int protocol = data == null ? -1 : data.getClientProtocol();
        List<String> lines = new ArrayList<>();
        lines.add("=== " + TIME.format(Instant.now()) + " " + player.getName() + " (" + player.getUniqueId() + ")"
                + dev.prisma.ac.gui.Lang.t(" protocollo ", " protocol ") + (protocol < 0 ? "?" : protocol)
                + (ctx.bedrockUuid ? " bedrock" + (ctx.floodgate == null ? "" : ctx.floodgate ? " (floodgate)" : dev.prisma.ac.gui.Lang.t(" (NON floodgate)", " (NOT floodgate)")) : "")
                + (proxy ? " proxy" : ""));
        String brand = s.getBrand();
        lines.add("brand: " + (brand == null ? dev.prisma.ac.gui.Lang.t("nessuno", "none") : brand + " (" + s.getBrandPhase() + ")")
                + dev.prisma.ac.gui.Lang.t(" | canali registrati: ", " | registered channels: ") + s.getRegistered().size() + dev.prisma.ac.gui.Lang.t(" | altri canali: ", " | other channels: ") + s.getOther().size()
                + dev.prisma.ac.gui.Lang.t(" | regole: ", " | rules: ") + (found.isEmpty() ? dev.prisma.ac.gui.Lang.t("nessuna", "none") : verb() + found));
        for (String line : s.getSequence()) {
            lines.add("  " + line);
        }
        append(lines);
    }

    private void writeLine(Player player, String text) {
        if (log) {
            append(Collections.singletonList(TIME.format(Instant.now()) + " " + player.getName() + " + " + text));
        }
    }

    private void append(List<String> lines) {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            synchronized (logLock) {
                try {
                    Files.createDirectories(logFile.getParentFile().toPath());
                    if (logFile.isFile() && logFile.length() > LOG_MAX_BYTES) {
                        Files.move(logFile.toPath(), new File(logFile.getParentFile(), DataFiles.CHANNELS_LOG + ".1").toPath(),
                                StandardCopyOption.REPLACE_EXISTING);
                    }
                    Files.write(logFile.toPath(), lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                            StandardOpenOption.APPEND);
                } catch (IOException broken) {
                    plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("[canali] non riesco a scrivere ", "[canali] cannot write ") + DataFiles.CHANNELS_LOG + ": " + broken);
                }
            }
        });
    }

    private static String shorten(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "..." : s;
    }
}
