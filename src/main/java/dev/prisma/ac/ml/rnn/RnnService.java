package dev.prisma.ac.ml.rnn;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * v10: the MX network shared by all players, plus a thread to
 * run it on.
 *
 * A window costs less than a millisecond, but it comes from the player's network
 * thread: better not to keep it busy. If the queued computations exceed 256
 * (server under load) new windows are discarded instead of
 * piling up memory. Without {@link #start} (the bench) it is computed
 * immediately, on the same thread: deterministic results.
 */
public final class RnnService {

    private static final Object LOCK = new Object();
    private static volatile RnnModel model;
    private static volatile boolean failed;
    private static volatile ThreadPoolExecutor executor;
    private static volatile Logger logger;

    private RnnService() {
    }

    /** At plugin startup: loads the weights and prepares the thread. */
    public static void start(Logger log) {
        logger = log;
        RnnModel m = model();
        if (m != null && log != null) {
            log.info(String.format(dev.prisma.ac.gui.Lang.t("Rete aim di MX caricata: %,d pesi, soglia %.3f", "MX aim network loaded: %,d weights, threshold %.3f"), m.getParameters(), m.getThreshold()));
        }
        synchronized (LOCK) {
            if (executor == null) {
                ThreadPoolExecutor ex = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
                        new ArrayBlockingQueue<>(256), r -> {
                            Thread t = new Thread(r, "PrismaAC-rnn");
                            t.setDaemon(true);
                            t.setPriority(Thread.NORM_PRIORITY - 1);
                            return t;
                        }, new ThreadPoolExecutor.DiscardPolicy());
                ex.allowCoreThreadTimeOut(true);
                executor = ex;
            }
        }
    }

    public static void stop() {
        synchronized (LOCK) {
            if (executor != null) {
                executor.shutdownNow();
                executor = null;
            }
        }
    }

    /** The model, loaded on the first request; null if the file is broken. */
    public static RnnModel model() {
        RnnModel m = model;
        if (m != null || failed) {
            return m;
        }
        synchronized (LOCK) {
            if (model == null && !failed) {
                try {
                    model = RnnModel.loadBundled();
                } catch (Exception error) {
                    failed = true;
                    Logger log = logger;
                    String msg = dev.prisma.ac.gui.Lang.t("Rete aim di MX non caricata, il check 'rnn' resta spento: ", "MX aim network not loaded, the 'rnn' check stays off: ") + error.getMessage();
                    if (log != null) {
                        log.warning(msg);
                    } else {
                        System.err.println(msg);
                    }
                }
            }
            return model;
        }
    }

    /** Runs the computation on the network thread (or immediately, on the bench). */
    public static void submit(Runnable task) {
        ThreadPoolExecutor ex = executor;
        if (ex == null) {
            task.run();
            return;
        }
        try {
            ex.execute(task);
        } catch (RejectedExecutionException ignored) {
            // off or full: one window is lost, not a big deal
        }
    }
}
