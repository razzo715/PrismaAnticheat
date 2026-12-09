package sim;

import dev.prisma.ac.Settings;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.util.Clock;
import org.bukkit.configuration.file.YamlConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Bench only: what the MX network (check {@code rnn}) would do with other settings, without running the
 * session again. A replay records, in order, the probability of every window ({@code AimRnnCheck.testProbabilities})
 * and the Aim and Combat flags; {@link #judge} then does what {@code AimRnnCheck.judge()} does on that log, for a
 * rule (threshold, history, needed) and for who may arm the network when it does not flag on its own.
 *
 * <p>The probability depends on {@code speedNorm}, applied before the network: one replay per value. The other keys
 * act after the network, so one log covers them all. Not replayed: a flag the real check would raise can cancel the
 * next hits (mitigation) and change what the other checks see afterwards.
 */
final class RnnReplay {

    /** {@code Check.AIM_LIKE} (private there): the combat checks whose flag arms the network. */
    static final Set<String> AIM_LIKE = Set.of("reaction", "silentaura", "switchaura", "killaura", "aurabot",
            "triggerbot");
    /** {@code corroborateMs}: how long a flag of another aim check arms the network. */
    static final long CORROBORATE_MS = 60_000L;
    /** The probability bands of MX's verdict (UNUSUAL, STRANGE, SUSPECTED). */
    static final double[] BANDS = {0.6, 0.7, 0.8, 0.9};

    /** The keys of the check: speedNorm acts before the network, the others after. threshold 0 = the model's. */
    record Rule(String name, double speedNorm, double threshold, int history, int needed) {
        String describe(double modelThreshold) {
            return String.format(java.util.Locale.ROOT, "speedNorm %s, threshold %s, %d of %d", fmt(speedNorm),
                    fmt(Math.round((threshold > 0.0 ? threshold : modelThreshold) * 1000.0) / 1000.0), needed, history);
        }
    }

    /** The stricter rule: speedNorm 1.5, the model's threshold, 3 windows out of 5. */
    static final Rule OURS = new Rule("ours", 1.5, 0.0, 5, 3);
    /** MX 5.4 as shipped: no speed normalization, every window above 0.6 is a flag. */
    static final Rule MX = new Rule("MX", 0.0, 0.6, 1, 1);

    /** Who may arm the network. */
    enum Armers {
        /** standalone: 1, nobody needed */
        STANDALONE,
        /** today: the Aim checks except rnn and derp, and AIM_LIKE */
        TODAY,
        /** today plus stillsnap (step 2 of the issue) */
        STILLSNAP
    }

    /** What the check would have done on one log. */
    static final class Outcome {
        int windows;
        /** windows above the rule's threshold */
        int over;
        /** the most windows above threshold among the last {@code history} */
        int maxOver;
        int flags;
        /** the window (1 = the first) that raised the first flag, 0 = none */
        int firstFlagWindow;
        /** times the history was enough but nobody armed the network */
        int blocked;
        /** windows judged while only a stillsnap flag (not one of today's) was within the last 60 s */
        int stillWindows;
        /** flags raised only because a stillsnap flag armed the network */
        int stillFlags;
    }

    private static final int WINDOW = 0;
    private static final int TODAY = 1;
    private static final int STILLSNAP = 2;
    private static final int RNN = 3;

    private record Event(long time, double p, int kind) {
    }

    private final List<Event> events = new ArrayList<>();

    /** {@code AimRnnCheck.testProbabilities}: the bench runs the network on the calling thread, at the window end. */
    void window(double p) {
        events.add(new Event(Clock.millis(), p, WINDOW));
    }

    /** Every Aim or Combat flag of the replay, in the order the checks raise them. */
    void flag(String name, String category) {
        if (name.equals("rnn")) {
            events.add(new Event(Clock.millis(), 0.0, RNN));
        } else if (name.equals("derp") || name.equals("hugeturn") || name.equals("fixedrange")) {
            return;
        } else if ("Aim".equals(category) || AIM_LIKE.contains(name)) {
            events.add(new Event(Clock.millis(), 0.0, TODAY));
        } else if (name.equals("stillsnap")) {
            events.add(new Event(Clock.millis(), 0.0, STILLSNAP));
        }
    }

    List<Double> probabilities() {
        List<Double> out = new ArrayList<>();
        for (Event e : events) {
            if (e.kind == WINDOW) {
                out.add(e.p);
            }
        }
        return out;
    }

    int windowsAbove(double cut) {
        int n = 0;
        for (Event e : events) {
            if (e.kind == WINDOW && e.p > cut) {
                n++;
            }
        }
        return n;
    }

    double maxProbability() {
        double max = 0.0;
        for (Event e : events) {
            if (e.kind == WINDOW) {
                max = Math.max(max, e.p);
            }
        }
        return max;
    }

    /** The rnn flags the real check raised during the replay. */
    int realFlags() {
        return count(RNN);
    }

    int stillsnapFlags() {
        return count(STILLSNAP);
    }

    private int count(int kind) {
        int n = 0;
        for (Event e : events) {
            if (e.kind == kind) {
                n++;
            }
        }
        return n;
    }

    /** AimRnnCheck.judge() on this log, with a rule and its armers (the history keeps 8 windows, as there). */
    Outcome judge(Rule rule, double modelThreshold, Armers armers) {
        double threshold = rule.threshold > 0.0 ? rule.threshold : modelThreshold;
        double[] history = new double[8];
        int keep = Math.max(1, Math.min(history.length, rule.history));
        int needed = Math.max(1, Math.min(keep, rule.needed));
        int count = 0;
        int next = 0;
        long lastToday = 0L;
        long lastStill = 0L;
        Outcome out = new Outcome();
        for (Event e : events) {
            if (e.kind == TODAY) {
                lastToday = e.time;
            } else if (e.kind == STILLSNAP) {
                lastStill = e.time;
            } else if (e.kind == WINDOW) {
                out.windows++;
                out.over += e.p > threshold ? 1 : 0;
                history[next] = e.p;
                next = (next + 1) % history.length;
                count = Math.min(count + 1, history.length);
                int over = 0;
                int seen = Math.min(keep, count);
                for (int i = 1; i <= seen; i++) {
                    if (history[(next - i + history.length) % history.length] > threshold) {
                        over++;
                    }
                }
                out.maxOver = Math.max(out.maxOver, over);
                boolean today = lastToday != 0L && e.time - lastToday <= CORROBORATE_MS;
                boolean still = lastStill != 0L && e.time - lastStill <= CORROBORATE_MS;
                if (still && !today) {
                    out.stillWindows++;
                }
                if (over < needed) {
                    continue;
                }
                boolean armed = armers == Armers.STANDALONE || today || (armers == Armers.STILLSNAP && still);
                if (!armed) {
                    out.blocked++;
                    continue;
                }
                if (out.flags == 0) {
                    out.firstFlagWindow = out.windows;
                }
                out.flags++;
                if (armers == Armers.STILLSNAP && !today) {
                    out.stillFlags++;
                }
                count = 0; // the next flag needs new evidence
            }
        }
        return out;
    }

    /** Loads a config into the settings the checks read on the bench (no plugin). */
    static void loadSettings(String yaml) {
        try {
            java.lang.reflect.Field f = Check.class.getDeclaredField("FACTORY");
            f.setAccessible(true);
            Settings s = (Settings) f.get(null);
            YamlConfiguration config = new YamlConfiguration();
            config.loadFromString(yaml);
            s.load(new dev.prisma.ac.compat.BukkitConfigView(config));
        } catch (ReflectiveOperationException | org.bukkit.configuration.InvalidConfigurationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The rnn section with a rule's speedNorm (the only key that acts before the network). */
    static String speedNormYaml(Rule rule) {
        return "  rnn:\n    speedNorm: " + fmt(rule.speedNorm) + "\n";
    }

    static String fmt(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }
}
