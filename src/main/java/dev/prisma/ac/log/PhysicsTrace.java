package dev.prisma.ac.log;

import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.platform.Platform;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.logging.Level;

/**
 * The physics trace: on every physics flag, the last movements the exact engine saw (position, keys, sprint as the
 * packets, the server and the key tell it, sent and predicted displacement, entity pushes, variant) are appended to
 * {@code physics/<player>.log}, so that an alert can be understood afterwards without debug turned on.
 *
 * The lines are built on the caller's thread, where the engine writes its arrays; only the file is written in the
 * background. A file past {@link #MAX_BYTES} becomes {@code <player>.old.log} (the previous one is dropped).
 */
public final class PhysicsTrace {

    private static final long MAX_BYTES = 2_000_000L;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Object LOCK = new Object();
    private static boolean errorLogged;

    private PhysicsTrace() {
    }

    public static void write(PlayerData data, String info) {
        Platform plugin = Platform.get();
        if (plugin == null || !plugin.isRunning()) {
            return;
        }
        String nl = System.lineSeparator();
        StringBuilder text = new StringBuilder(4096);
        text.append(LocalDateTime.now().format(STAMP)).append(" physics ").append(info)
                .append(" | ping ").append(data.getTransactionPing()).append(" ms").append(nl);
        for (String line : data.getExactEngine().trailLines()) {
            text.append(line).append(nl);
        }
        text.append(blocksAround(data)).append(nl);
        File file = new File(new File(plugin.dataFolder(), "physics"), data.getName() + ".log");
        String block = text.toString();
        plugin.runAsync(() -> append(plugin, file, block));
    }

    /**
     * The solid blocks around the feet as the engine has them in its world snapshot: offset from the feet block,
     * name, height of the top of the shape (1.5 = fence or wall). It tells which block a flag was about.
     */
    private static String blocksAround(PlayerData data) {
        double[] at = data.getPacketPosition();
        dev.prisma.ac.physics.CollisionSnapshot snapshot = data.getCollisionSnapshot();
        if (at == null || snapshot == null) {
            return "    blocks: -";
        }
        int fx = dev.prisma.ac.physics.CollisionSnapshot.floor(at[0]);
        int fy = dev.prisma.ac.physics.CollisionSnapshot.floor(at[1]);
        int fz = dev.prisma.ac.physics.CollisionSnapshot.floor(at[2]);
        StringBuilder out = new StringBuilder("    blocks (feet x=")
                .append(String.format(java.util.Locale.ROOT, "%.3f y=%.3f z=%.3f", at[0], at[1], at[2])).append("):");
        int listed = 0;
        for (int dy = -1; dy <= 2; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    dev.prisma.ac.physics.CellInfo cell = snapshot.get(fx + dx, fy + dy, fz + dz);
                    if (cell == null) {
                        continue;
                    }
                    double[] b = cell.boxes;
                    if (b == null || b.length == 0) {
                        continue;
                    }
                    double top = 0.0;
                    for (int i = 0; i < b.length; i += 6) {
                        top = Math.max(top, b[i + 4]);
                    }
                    out.append(' ').append(dx).append(',').append(dy).append(',').append(dz).append('=')
                            .append(cell.name).append(String.format(java.util.Locale.ROOT, "^%.3f", top));
                    listed++;
                }
            }
        }
        return listed == 0 ? out.append(" none").toString() : out.toString();
    }

    private static void append(Platform plugin, File file, String text) {
        synchronized (LOCK) {
            try {
                File folder = file.getParentFile();
                if (!folder.isDirectory() && !folder.mkdirs()) {
                    throw new IOException("cannot create " + folder);
                }
                if (file.length() > MAX_BYTES) {
                    File old = new File(folder, file.getName().replace(".log", ".old.log"));
                    if (old.exists() && !old.delete()) {
                        throw new IOException("cannot delete " + old);
                    }
                    if (!file.renameTo(old)) {
                        throw new IOException("cannot rename " + file);
                    }
                }
                try (Writer out = new OutputStreamWriter(new FileOutputStream(file, true), StandardCharsets.UTF_8)) {
                    out.write(text);
                }
            } catch (IOException e) {
                if (!errorLogged) {
                    errorLogged = true;
                    plugin.logger().log(Level.WARNING, dev.prisma.ac.gui.Lang.t(
                            "traccia di physics non scritta (una volta sola)", "physics trace not written (logged only once)"), e);
                }
            }
        }
    }
}
