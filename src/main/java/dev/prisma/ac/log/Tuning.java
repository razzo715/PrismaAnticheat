package dev.prisma.ac.log;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BiFunction;

/**
 * 0.12.1: from the staff's votes ([V] right, [F] false) to advice on the thresholds. Pure logic.
 *
 * <table>
 *   <tr><th>precision</th><th>advice</th></tr>
 *   <tr><td>fewer than {@code minVotes} votes</td><td>few votes: no advice (a single case says nothing)</td></tr>
 *   <tr><td>below 60%</td><td>raise: maxBuffer x1.5 (more episodes are needed for an alert)</td></tr>
 *   <tr><td>60-85%</td><td>worth watching: maxBuffer x1.25</td></tr>
 *   <tr><td>from 95%, at least twice the votes, no false ones</td><td>reliable: if it doesn't punish, you can
 *       turn on {@code punishable}</td></tr>
 * </table>
 * If one signal of the check alone accounts for most of the false ones (at least 2), that is pointed out: it is the
 * one to look at first. maxBuffer is the threshold every check has; the finer ones (tolerances, signal weights)
 * are decided by whoever knows the check, by looking at the false ones in {@code flags/verdetti.log}.
 */
public final class Tuning {

    public static final double LOW = 0.60;
    public static final double OK = 0.85;
    public static final double RELIABLE = 0.95;

    public enum Level {
        ALZA, GUARDA, AFFIDABILE, POCHI_VOTI
    }

    /**
     * A piece of advice. {@code key}/{@code to} (if not null) are the change that the [Applica] button writes to
     * the config: {@code checks.<check>.<key> = to}.
     */
    public record Advice(String check, Level level, double precision, int right, int wrong, String text,
                         String key, Double from, Double to) {
    }

    private Tuning() {
    }

    /**
     * @param current the current value of checks.&lt;check&gt;.&lt;key&gt; in the config, null if the check doesn't
     *                have it
     */
    public static List<Advice> advise(FlagStats stats, BiFunction<String, String, Double> current, int minVotes) {
        List<Advice> out = new ArrayList<>();
        for (FlagStats.Precision p : stats.precision()) {
            Advice a = advise(p, stats.signals(p.check()), current, minVotes);
            if (a != null) {
                out.add(a);
            }
        }
        return out;
    }

    /** The advice for a check (null = fine, nothing to say). */
    public static Advice advise(FlagStats.Precision p, List<FlagStats.Precision> signals,
                                BiFunction<String, String, Double> current, int minVotes) {
        String check = p.check();
        double precision = p.value();
        String head = percent(precision) + " (" + p.right() + dev.prisma.ac.gui.Lang.t(" giusti, ", " correct, ") + p.wrong() + dev.prisma.ac.gui.Lang.t(" falsi)", " false)");
        if (p.votes() < minVotes) {
            return new Advice(check, Level.POCHI_VOTI, precision, p.right(), p.wrong(),
                    head + dev.prisma.ac.gui.Lang.t(": servono almeno ", ": needs at least ") + minVotes + dev.prisma.ac.gui.Lang.t(" voti per un consiglio", " votes for advice"), null, null, null);
        }
        if (precision < OK) {
            double factor = precision < LOW ? 1.5 : 1.25;
            Double buffer = current.apply(check, "maxBuffer");
            StringBuilder text = new StringBuilder(head).append(": ");
            String key = null;
            Double to = null;
            if (buffer != null && buffer > 0.0) {
                to = nice(buffer * factor);
                key = "maxBuffer";
                text.append(precision < LOW ? dev.prisma.ac.gui.Lang.t("troppi falsi, alza ", "too many false flags, raise ") : dev.prisma.ac.gui.Lang.t("un po' di falsi, alza ", "some false flags, raise "))
                        .append(dev.prisma.ac.gui.Lang.t("maxBuffer da ", "maxBuffer from ")).append(fmt(buffer)).append(dev.prisma.ac.gui.Lang.t(" a ", " to ")).append(fmt(to));
            } else {
                text.append(precision < LOW ? dev.prisma.ac.gui.Lang.t("troppi falsi: alza le sue soglie", "too many false flags: raise its thresholds") : dev.prisma.ac.gui.Lang.t("un po' di falsi: alza un po' le sue soglie", "some false flags: raise its thresholds a little"))
                        .append(dev.prisma.ac.gui.Lang.t(" (o abbassa il suo livello nel menu)", " (or lower its level in the menu)"));
            }
            FlagStats.Precision worst = signals.isEmpty() ? null : signals.get(0);
            if (worst != null && !"-".equals(worst.signal()) && worst.wrong() >= 2
                    && worst.wrong() * 2 > p.wrong()) {
                text.append(dev.prisma.ac.gui.Lang.t("; il segnale ", "; the signal ")).append(worst.signal()).append(dev.prisma.ac.gui.Lang.t(" fa ", " causes ")).append(worst.wrong())
                        .append(dev.prisma.ac.gui.Lang.t(" dei ", " of the ")).append(p.wrong()).append(dev.prisma.ac.gui.Lang.t(" falsi: guardalo per primo", " false flags: look at it first"));
            }
            return new Advice(check, precision < LOW ? Level.ALZA : Level.GUARDA, precision, p.right(), p.wrong(),
                    text.toString(), key, buffer, to);
        }
        if (precision >= RELIABLE && p.wrong() == 0 && p.votes() >= 2 * minVotes) {
            Double punishable = current.apply(check, "punishable");
            if (punishable != null && punishable < 0.5) {
                return new Advice(check, Level.AFFIDABILE, precision, p.right(), p.wrong(),
                        head + dev.prisma.ac.gui.Lang.t(": affidabile, se vuoi puo' punire (punishable 1)", ": reliable, it can punish if you want (punishable 1)"), "punishable", punishable, 1.0);
            }
        }
        return null;
    }

    /** A "round" value: integers above 10, halves below. */
    static double nice(double value) {
        if (value >= 10.0) {
            return Math.ceil(value);
        }
        return Math.ceil(value * 2.0) / 2.0;
    }

    public static String percent(double value) {
        return Double.isNaN(value) ? "-" : Math.round(value * 100.0) + "%";
    }

    public static String fmt(double value) {
        return value == Math.rint(value) ? String.valueOf((long) value)
                : String.format(Locale.ROOT, "%.2f", value).replaceAll("0+$", "");
    }
}
