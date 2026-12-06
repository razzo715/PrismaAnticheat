package dev.prisma.aimrec;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

/**
 * One gzip CSV file, written by its own daemon thread so a slow disk never stalls a frame. The game thread only
 * puts finished lines in a bounded queue; when the queue is full the line is dropped and counted, and the count
 * is written as a comment when the file closes. Every few seconds the writer does a gzip sync flush, so if the
 * game crashes the file is readable up to the last flush.
 */
final class CsvWriter {
    private static final String END = new String("end of file");
    private static final long FLUSH_NS = TimeUnit.SECONDS.toNanos(5);

    private final BlockingQueue<String> queue = new ArrayBlockingQueue<>(200_000);
    private final Thread thread;
    private final Path file;
    private long dropped;
    private volatile boolean failed;

    CsvWriter(Path file, List<String> firstLines) throws IOException {
        this.file = file;
        Writer w = new OutputStreamWriter(new GZIPOutputStream(new BufferedOutputStream(
                Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), 1 << 16),
                1 << 16, true), StandardCharsets.UTF_8);
        for (String line : firstLines) {
            w.write(line);
            w.write('\n');
        }
        thread = new Thread(() -> run(w), "aimrec-writer");
        thread.setDaemon(true);
        thread.start();
    }

    Path file() {
        return file;
    }

    /** True once a write failed (disk full, file removed): the caller stops recording. */
    boolean failed() {
        return failed;
    }

    /** Game thread: never blocks. */
    void add(String line) {
        if (!queue.offer(line)) {
            dropped++;
        }
    }

    /** Game thread. With {@code wait} it waits (at most 5 s) until the file is complete, as when the game quits. */
    void close(boolean wait) {
        try {
            if (dropped > 0) {
                queue.offer("# dropped " + dropped + " lines (queue full)", 1, TimeUnit.SECONDS);
            }
            if (!queue.offer(END, 2, TimeUnit.SECONDS)) {
                thread.interrupt();
            }
            if (wait) {
                thread.join(5000);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void run(Writer w) {
        long lastFlush = System.nanoTime();
        try (w) {
            while (true) {
                String line = queue.poll(1, TimeUnit.SECONDS);
                if (line == END) {
                    break;
                }
                if (line != null) {
                    w.write(line);
                    w.write('\n');
                }
                long now = System.nanoTime();
                if (now - lastFlush > FLUSH_NS) {
                    w.flush();
                    lastFlush = now;
                }
            }
        } catch (IOException e) {
            failed = true;
            AimRec.LOG.warn("aimrec: cannot write {}: {}", file.getFileName(), e.toString());
        } catch (InterruptedException e) {
            failed = true;
        }
    }
}
