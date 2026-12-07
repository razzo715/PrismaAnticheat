package dev.prisma.ac.log;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.data.PlayerData;
import org.bukkit.configuration.file.FileConfiguration;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Replay as evidence: when a ban starts (by hand, from the ladder, from the
 * per-check punishment or queued by the banwave) the player's last seconds
 * end up in {@code plugins/PrismaAC/replay/}. This way every ban has its own
 * evidence, and an appeal is answered with data, not from memory.
 *
 * Players who leave stay "snapshottable" for {@code keepAfterQuitMinutes}: staff
 * who ban someone who just left, the banwave and the freeze with ban on quit
 * still find their last seconds.
 *
 * The snapshot is taken on the main thread (a moment), the file is written by
 * its own thread. Two bans of the same player a few seconds apart (ladder +
 * per-check punishment) save a single file.
 */
public final class ReplayService {

    private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final DateTimeFormatter HUMAN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** What is written at the top of the file besides the rows. */
    public record Meta(String name, UUID uuid, String reason, String by, long savedAt, String client,
                       int protocol, int ping, double tps) {
    }

    private record Recent(ReplayBuffer buffer, String name, long quitAt) {
    }

    private final PrismaPlugin plugin;
    private final File folder;
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "PrismaAC-replay");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<UUID, Recent> recent = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastSaved = new ConcurrentHashMap<>();

    private volatile boolean enabled = true;
    private volatile boolean onBan = true;
    private volatile boolean onKick;
    private volatile long keepAfterQuitMs = 10 * 60_000L;
    private volatile int keepDays;

    public ReplayService(PrismaPlugin plugin, File dataFolder) {
        this.plugin = plugin;
        this.folder = new File(dataFolder, "replay");
    }

    public void load(FileConfiguration config) {
        enabled = config.getBoolean("replay.enabled", true);
        onBan = config.getBoolean("replay.onBan", true);
        onKick = config.getBoolean("replay.onKick", false);
        ReplayBuffer.seconds = Math.max(5, Math.min(300, config.getInt("replay.seconds", 60)));
        keepAfterQuitMs = Math.max(0, config.getInt("replay.keepAfterQuitMinutes", 10)) * 60_000L;
        keepDays = Math.max(0, config.getInt("replay.keepDays", 0));
        io.execute(this::prune);
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** The player leaves: their buffer stays for a while (ConnectionListener, before removing the data). */
    public void onQuit(PlayerData data) {
        if (enabled && keepAfterQuitMs > 0L) {
            recent.put(data.getUuid(), new Recent(data.getReplay(), data.getName(), System.currentTimeMillis()));
        }
    }

    /** Main thread, every minute: drop the buffers of players who left too long ago. */
    public void tick() {
        long now = System.currentTimeMillis();
        recent.values().removeIf(r -> now - r.quitAt() > keepAfterQuitMs);
        lastSaved.values().removeIf(at -> now - at > 60_000L);
    }

    /**
     * A punishment has started. {@code ban} = ban (or queued for a
     * ban); otherwise kick. Does nothing if replay is off for
     * that type. Main thread.
     */
    public void onPunish(UUID uuid, String name, String reason, String by, boolean ban) {
        if (!enabled || (ban ? !onBan : !onKick)) {
            return;
        }
        Long last = uuid == null ? null : lastSaved.get(uuid);
        if (last != null && System.currentTimeMillis() - last < 30_000L) {
            return; // ladder + per-check punishment + banwave at the same moment: a single file
        }
        String file = save(uuid, name, reason, by);
        if (file != null) {
            plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("Replay di ", "Replay of ") + name + dev.prisma.ac.gui.Lang.t(" salvato come prova: replay/", " saved as evidence: replay/") + file);
            if (plugin.getPunishments() != null) {
                plugin.getPunishments().log(LocalDateTime.now().format(HUMAN) + " | " + name
                        + dev.prisma.ac.gui.Lang.t(" | replay salvato: replay/", " | replay saved: replay/") + file);
            }
        }
    }

    /**
     * Saves a player's last seconds now. Main thread.
     *
     * @return the file name, or null if there is no data (never joined,
     *         left too long ago, replay off).
     */
    public String save(UUID uuid, String name, String reason, String by) {
        if (!enabled) {
            return null;
        }
        PlayerData data = uuid == null ? null : plugin.getDataManager().get(uuid);
        if (data == null && name != null) {
            for (PlayerData candidate : plugin.getDataManager().all()) {
                if (candidate.getName().equalsIgnoreCase(name)) {
                    data = candidate;
                    break;
                }
            }
        }
        ReplayBuffer buffer;
        String realName;
        int protocol = -1;
        int ping = -1;
        UUID id = uuid;
        if (data != null) {
            buffer = data.getReplay();
            realName = data.getName();
            protocol = data.getClientProtocol();
            ping = data.getTransactionPing();
            id = data.getUuid();
        } else {
            Recent r = uuid == null ? null : recent.get(uuid);
            if (r == null && name != null) {
                for (Map.Entry<UUID, Recent> e : recent.entrySet()) {
                    if (e.getValue().name().equalsIgnoreCase(name)) {
                        r = e.getValue();
                        id = e.getKey();
                        break;
                    }
                }
            }
            if (r == null) {
                return null;
            }
            buffer = r.buffer();
            realName = r.name();
        }
        long now = dev.prisma.ac.util.Clock.millis();
        ReplayBuffer.Snapshot snapshot = buffer.snapshot(now, ReplayBuffer.seconds * 1000L);
        if (snapshot.rows().isEmpty() && snapshot.events().isEmpty()) {
            return null;
        }
        String client = "?";
        double tps = 20.0;
        if (plugin.getStaff() != null && id != null) {
            client = plugin.getStaff().getBrands().brand(id);
            tps = plugin.getStaff().getTps();
        }
        Meta meta = new Meta(realName, id, reason == null ? "-" : reason, by == null ? "-" : by,
                System.currentTimeMillis(), client, protocol, ping, tps);
        String fileName = safe(realName) + "_" + LocalDateTime.now().format(FILE_STAMP) + ".txt";
        File target = new File(folder, fileName);
        if (id != null) {
            lastSaved.put(id, System.currentTimeMillis());
        }
        io.execute(() -> {
            try {
                write(snapshot, meta, target);
            } catch (IOException error) {
                plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Replay di ", "Replay of ") + realName + dev.prisma.ac.gui.Lang.t(" non salvato: ", " not saved: ") + error.getMessage());
            }
        });
        return fileName;
    }

    /** A player's saved replays (by name), most recent first. */
    public List<File> list(String name) {
        // name_yyyymmdd-hhmmss.txt: "Mario" must not also pick up the files of "Mario_x"
        java.util.regex.Pattern own = java.util.regex.Pattern.compile(
                java.util.regex.Pattern.quote(safe(name)) + "_\\d{8}-\\d{6}\\.txt",
                java.util.regex.Pattern.CASE_INSENSITIVE);
        File[] files = folder.listFiles((dir, n) -> own.matcher(n).matches());
        List<File> list = files == null ? new ArrayList<>() : new ArrayList<>(Arrays.asList(files));
        list.sort(Comparator.comparing(File::getName).reversed());
        return list;
    }

    /** On shutdown: the files being written are finished, then that's it. */
    public void shutdown() {
        io.shutdown();
        try {
            io.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void prune() {
        int days = keepDays;
        if (days <= 0) {
            return;
        }
        File[] files = folder.listFiles((dir, n) -> n.endsWith(".txt"));
        if (files == null) {
            return;
        }
        long cutoff = System.currentTimeMillis() - days * 86_400_000L;
        for (File file : files) {
            if (file.lastModified() < cutoff && !file.delete()) {
                plugin.getLogger().fine(dev.prisma.ac.gui.Lang.t("Replay vecchio non cancellato: ", "Old replay not deleted: ") + file.getName());
            }
        }
    }

    static String safe(String name) {
        return name == null ? "?" : name.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    // ------------------------------------------------------------------
    // The file
    // ------------------------------------------------------------------

    public static void write(ReplayBuffer.Snapshot snapshot, Meta meta, File file) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException(dev.prisma.ac.gui.Lang.t("impossibile creare ", "cannot create ") + parent.getAbsolutePath());
        }
        Files.write(file.toPath(), render(snapshot, meta).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The file text: a readable header (who, why, the flags in
     * time order), then events and ticks as comma-separated rows,
     * with the time in ms relative to the save (negative = before).
     */
    public static String render(ReplayBuffer.Snapshot snapshot, Meta meta) {
        StringBuilder out = new StringBuilder(64 * (snapshot.rows().size() + snapshot.events().size() + 30));
        long t0 = snapshot.takenAt();
        List<ReplayBuffer.Row> rows = snapshot.rows();
        int swings = 0;
        int attacks = 0;
        double maxSpeed = 0.0;
        for (int i = 0; i < rows.size(); i++) {
            ReplayBuffer.Row r = rows.get(i);
            swings += r.swings();
            attacks += r.attacks();
            if (i > 0) {
                ReplayBuffer.Row p = rows.get(i - 1);
                double h = Math.hypot(r.x() - p.x(), r.z() - p.z());
                if (h < 10.0) { // a teleport is not speed
                    maxSpeed = Math.max(maxSpeed, h);
                }
            }
        }
        out.append(dev.prisma.ac.gui.Lang.t("# PrismaAC - prova registrata (replay)\n", "# PrismaAC - recorded evidence (replay)\n"));
        out.append(dev.prisma.ac.gui.Lang.t("# giocatore: ", "# player: ")).append(meta.name()).append(" (").append(meta.uuid()).append(")\n");
        out.append(dev.prisma.ac.gui.Lang.t("# motivo: ", "# reason: ")).append(meta.reason()).append(dev.prisma.ac.gui.Lang.t("  -  da: ", "  -  by: ")).append(meta.by()).append('\n');
        out.append(dev.prisma.ac.gui.Lang.t("# salvato: ", "# saved: ")).append(Instant.ofEpochMilli(meta.savedAt()).atZone(ZoneId.systemDefault())
                .toLocalDateTime().format(HUMAN)).append('\n');
        out.append("# client: ").append(meta.client()).append(dev.prisma.ac.gui.Lang.t(", protocollo ", ", protocol "))
                .append(meta.protocol() < 0 ? "?" : String.valueOf(meta.protocol()))
                .append(", ping ").append(meta.ping() < 0 ? "?" : meta.ping() + " ms")
                .append(", TPS ").append(String.format(Locale.ROOT, "%.1f", meta.tps())).append('\n');
        out.append(dev.prisma.ac.gui.Lang.t("# durata: ", "# duration: ")).append(String.format(Locale.ROOT, "%.1f", snapshot.durationMs() / 1000.0))
                .append(" s, ").append(rows.size()).append(dev.prisma.ac.gui.Lang.t(" pacchetti di movimento, ", " movement packets, "))
                .append(snapshot.countEvents("FLAG")).append(dev.prisma.ac.gui.Lang.t(" flag, ", " flags, "))
                .append(attacks).append(dev.prisma.ac.gui.Lang.t(" colpi, ", " hits, ")).append(swings).append(dev.prisma.ac.gui.Lang.t(" click (swing), CPS max ", " clicks (swing), CPS max "))
                .append(maxCps(rows)).append(dev.prisma.ac.gui.Lang.t(", velocita' orizzontale max ", ", max horizontal speed "))
                .append(String.format(Locale.ROOT, "%.3f", maxSpeed)).append(dev.prisma.ac.gui.Lang.t(" blocchi/pacchetto\n", " blocks/packet\n"));
        out.append(dev.prisma.ac.gui.Lang.t("#\n# FLAG (secondi prima del salvataggio)\n", "#\n# FLAG (seconds before saving)\n"));
        boolean any = false;
        for (ReplayBuffer.Event e : snapshot.events()) {
            if (e.text().startsWith("FLAG,")) {
                any = true;
                out.append("#  ").append(String.format(Locale.ROOT, "%8.2f s  ", (e.time() - t0) / 1000.0))
                        .append(e.text().substring(5)).append('\n');
            }
        }
        if (!any) {
            out.append(dev.prisma.ac.gui.Lang.t("#  (nessun flag in questa finestra)\n", "#  (no flags in this window)\n"));
        }
        out.append(dev.prisma.ac.gui.Lang.t("#\n# EVENTI: t_ms,tipo,dettaglio\n", "#\n# EVENTS: t_ms,type,detail\n"));
        for (ReplayBuffer.Event e : snapshot.events()) {
            out.append(e.time() - t0).append(',').append(e.text().replace('\n', ' ')).append('\n');
        }
        out.append(dev.prisma.ac.gui.Lang.t(
                "#\n# TICK: t_ms,tickClient,x,y,z,yaw,pitch,aTerra,sprint,sneak,usaOggetto,veicolo,click,colpi,scartoPredizione\n",
                "#\n# TICK: t_ms,clientTick,x,y,z,yaw,pitch,onGround,sprint,sneak,usingItem,vehicle,clicks,hits,predictionOffset\n"));
        for (ReplayBuffer.Row r : rows) {
            byte s = r.state();
            out.append(r.time() - t0).append(',').append(r.clientTick()).append(',')
                    .append(String.format(Locale.ROOT, "%.4f,%.4f,%.4f,%.2f,%.2f", r.x(), r.y(), r.z(),
                            r.yaw(), r.pitch()))
                    .append(',').append((s & ReplayBuffer.GROUND) != 0 ? 1 : 0)
                    .append(',').append((s & ReplayBuffer.SPRINT) != 0 ? 1 : 0)
                    .append(',').append((s & ReplayBuffer.SNEAK) != 0 ? 1 : 0)
                    .append(',').append((s & ReplayBuffer.USING) != 0 ? 1 : 0)
                    .append(',').append((s & ReplayBuffer.VEHICLE) != 0 ? 1 : 0)
                    .append(',').append(r.swings()).append(',').append(r.attacks()).append(',')
                    .append(Float.isNaN(r.offset()) ? "" : String.format(Locale.ROOT, "%.4f", r.offset()))
                    .append('\n');
        }
        return out.toString();
    }

    /** The maximum number of clicks (swings) in any single second of the window. */
    static int maxCps(List<ReplayBuffer.Row> rows) {
        int best = 0;
        int sum = 0;
        int start = 0;
        for (int i = 0; i < rows.size(); i++) {
            sum += rows.get(i).swings();
            while (rows.get(i).time() - rows.get(start).time() >= 1000L) {
                sum -= rows.get(start).swings();
                start++;
            }
            best = Math.max(best, sum);
        }
        return best;
    }
}
