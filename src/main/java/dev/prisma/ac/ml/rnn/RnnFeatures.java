package dev.prisma.ac.ml.rnn;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * v10: the features that MX's network expects as input.
 *
 * The network was trained by MX on these exact formulas, odd ones
 * included: if we changed even a single one (for example the "kurtosis" that
 * divides by the sum instead of by the number of values, or the entropy used
 * through its hashCode) the network would see numbers different from the ones
 * it learned on and would be wrong without raising any error. That's why
 * NOTHING is "fixed" here: it is reproduced. The bench compares the results
 * with those of MX's original implementation bit for bit.
 *
 * How it works:
 * <ol>
 *   <li>the sequence of rotations (delta yaw, delta pitch) becomes the
 *       sequence of magnitudes {@code hypot(dy, dp)};</li>
 *   <li>it is split into 2-15 windows of about 20 (at least 15);</li>
 *   <li>for each window 16 numbers: entropy, Kolmogorov test on the
 *       differences, outliers+duplicates, distinct values, skewness, kurtosis,
 *       deviation, Gini, coefficient of variation, IQR, mean-mode and
 *       four "robotic movement" counters;</li>
 *   <li>each number is divided by its scale and squashed into (-1, 1)
 *       with x / (1 + |x|).</li>
 * </ol>
 */
final class RnnFeatures {

    static final int SIZE = 16;

    private static final double[] SCALES = {
            5.0, 0.5, 10.0, 20.0, 3.0, 10.0, 20.0, 0.5, 1.0, 15.0, 5.0, 2.0, 2.0, 2.0, 2.0, 1.0
    };

    private RnnFeatures() {
    }

    /** Rows of the sequence and mask (1 = real row, 0 = padding). */
    static final class Sequence {
        final double[][] x;
        final double[] mask;

        Sequence(double[][] x, double[] mask) {
            this.x = x;
            this.mask = mask;
        }
    }

    /** MX's "statistical" path (sequences of 40 rotations and up). */
    static Sequence statistical(double[] yaw, double[] pitch, int length) {
        int windows = Math.min(15, Math.max(2, length / 20));
        int size = Math.max(15, length / windows);

        double[][] rows = new double[windows][];
        int used = 0;
        for (int w = 0; w < windows; w++) {
            int start = w * size;
            if (start >= length) {
                break;
            }
            int end = (w == windows - 1) ? length : Math.min(length, start + size);
            if (end - start < 3) {
                continue;
            }
            double[] magnitudes = new double[end - start];
            for (int i = start; i < end; i++) {
                magnitudes[i - start] = Math.hypot(yaw[i], pitch[i]);
            }
            rows[used++] = extract(magnitudes);
        }

        int total = Math.max(2, used);
        double[][] x = new double[total][];
        double[] mask = new double[total];
        for (int i = 0; i < total; i++) {
            x[i] = i < used ? rows[i] : new double[SIZE];
            mask[i] = i < used ? 1.0 : 0.0;
        }
        return new Sequence(x, mask);
    }

    /** The 16 features of a window, already scaled. */
    static double[] extract(double[] v) {
        double[] f = new double[SIZE];
        f[0] = safe(entropyHash(v));
        f[1] = safe(jiffKolmogorov(v));
        f[2] = safe(outliers(v) + duplicates(v));
        f[3] = safe(distinct(v) / 2);
        f[4] = safe(skewness(v));
        f[5] = safe(kurtosis(v));
        f[6] = safe(Math.sqrt(variance(v)));
        f[7] = safe(gini(v));
        f[8] = safe(variation(v));
        f[9] = safe(iqr(v));
        f[10] = safe(Math.abs(average(v) - mode(v)));
        int[] robot = robotic(v);
        for (int i = 0; i < 4; i++) {
            f[11 + i] = robot[i];
        }
        f[15] = 0.0;
        for (int i = 0; i < SIZE; i++) {
            double n = f[i] / SCALES[i];
            f[i] = n / (1.0 + Math.abs(n));
        }
        return f;
    }

    private static double safe(double v) {
        return Double.isNaN(v) || Double.isInfinite(v) ? 0.0 : v;
    }

    // ------------------------------------------------------------ statistics
    // All in the original's summation order: the order changes the last bit, and
    // the entropy goes through a hashCode, where the last bit changes everything.

    static double average(double[] v) {
        double sum = 0.0;
        for (double d : v) {
            sum += d;
        }
        double r = sum / v.length;
        return Double.isNaN(r) ? 0 : r;
    }

    static double variance(double[] v) {
        double sum = 0.0;
        for (double d : v) {
            sum += d;
        }
        double avg = sum / v.length;
        double var = 0.0;
        for (double d : v) {
            var += Math.pow(d - avg, 2.0);
        }
        return var / v.length;
    }

    static double skewness(double[] v) {
        double sum = 0.0;
        for (double d : v) {
            sum += d;
        }
        double[] s = v.clone();
        Arrays.sort(s);
        int n = v.length;
        double mean = sum / n;
        double median = (n % 2 != 0) ? s[n / 2] : (s[(n - 1) / 2] + s[n / 2]) / 2;
        return 3 * (mean - median) / variance(v);
    }

    /**
     * MX's "kurtosis": divides by (variance / SUM)^2, not by the
     * variance squared. In practice it grows with the square of the mean
     * speed, and it is the main reason why the network on its own reacts to
     * speed (see RnnModel#normalize).
     */
    static double kurtosis(double[] v) {
        double sum = 0.0;
        int count = v.length;
        for (double d : v) {
            sum += d;
        }
        if (count < 3.0) {
            return 0.0;
        }
        double first = count * (count + 1.0) / ((count - 1.0) * (count - 2.0) * (count - 3.0));
        double second = 3.0 * Math.pow(count - 1.0, 2.0) / ((count - 2.0) * (count - 3.0));
        double avg = sum / count;
        double var = 0.0;
        double var2 = 0.0;
        for (double d : v) {
            var += Math.pow(avg - d, 2.0);
            var2 += Math.pow(avg - d, 4.0);
        }
        return first * (var2 / Math.pow(var / sum, 2.0)) - second;
    }

    static double variation(double[] v) {
        double mean = average(v);
        return mean == 0 ? 0 : Math.sqrt(variance(v)) / mean;
    }

    static double gini(double[] v) {
        double[] s = v.clone();
        Arrays.sort(s);
        int n = s.length;
        double sum = 0;
        for (double a : s) {
            for (int j = 0; j < n; j++) {
                sum += Math.abs(a - s[j]);
            }
        }
        double mean = average(v);
        return mean == 0 ? 0 : sum / (2 * n * n * mean);
    }

    static double iqr(double[] v) {
        double[] s = v.clone();
        Arrays.sort(s);
        return percentile(s, 75) - percentile(s, 25);
    }

    private static double percentile(double[] sorted, double p) {
        int index = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        if (index < 0) {
            index = 0;
        }
        if (index >= sorted.length) {
            index = sorted.length - 1;
        }
        return sorted[index];
    }

    /** Mode with tolerance 0.001; on a tie NaN (which then becomes 0). */
    static double mode(double[] v) {
        double maxValue = -1.0d;
        int maxCount = 0;
        for (int i = 0; i < v.length; ++i) {
            double current = v[i];
            int count = 1;
            for (int j = i + 1; j < v.length; ++j) {
                if (Math.abs(v[j] - current) < 0.001) {
                    ++count;
                }
            }
            if (count > maxCount) {
                maxCount = count;
                maxValue = current;
            } else if (count == maxCount) {
                maxValue = Double.NaN;
            }
        }
        return maxValue;
    }

    /** Distinct values (Double equality, like Stream#distinct). */
    static int distinct(double[] v) {
        long[] bits = new long[v.length];
        for (int i = 0; i < v.length; i++) {
            bits[i] = Double.doubleToLongBits(v[i]);
        }
        Arrays.sort(bits);
        int n = v.length == 0 ? 0 : 1;
        for (int i = 1; i < bits.length; i++) {
            if (bits[i] != bits[i - 1]) {
                n++;
            }
        }
        return n;
    }

    static int duplicates(double[] v) {
        return v.length - distinct(v);
    }

    /**
     * Outliers with the quartile method, but on the two HALVES OF THE SEQUENCE
     * (unsorted): that's how MX does it and that's how the network learned.
     */
    static int outliers(double[] v) {
        int half = v.length / 2;
        double q1 = median(v, 0, half);
        double q3 = median(v, half, v.length);
        double range = Math.abs(q1 - q3);
        double low = q1 - 1.5 * range;
        double high = q3 + 1.5 * range;
        int n = 0;
        for (double d : v) {
            if (d < low) {
                n++;
            } else if (d > high) {
                n++;
            }
        }
        return n;
    }

    /** MX's "median": the middle element of the sub-list, unsorted. */
    private static double median(double[] v, int from, int to) {
        int size = to - from;
        if (size % 2 == 0) {
            return (v[from + size / 2] + v[from + size / 2 - 1]) / 2;
        }
        return v[from + size / 2];
    }

    /** Shannon entropy passed through Double#hashCode, divided by 10000. */
    static int entropyHash(double[] v) {
        List<Double> data = new ArrayList<>(v.length);
        for (double d : v) {
            data.add(d);
        }
        // Same grouping (HashMap) and same summation (DoubleStream) as MX:
        // the order of the terms decides the last bit, and the hash depends on it.
        Map<Double, Long> freq = data.stream()
                .collect(Collectors.groupingBy(Number::doubleValue, Collectors.counting()));
        double total = data.size();
        double entropy = -freq.values().stream()
                .mapToDouble(count -> (count / total) * (Math.log(count / total) / Math.log(2)))
                .sum();
        return Double.hashCode(entropy) / 10000;
    }

    /** Kolmogorov-Smirnov (against the line y = x) of the differences, / 4. */
    static int jiffKolmogorov(double[] v) {
        if (v.length < 2) {
            return 0;
        }
        double[] jiff = new double[v.length - 1];
        float old = (float) v[0];
        for (int i = 1; i < v.length; i++) {
            float n = (float) v[i];
            jiff[i - 1] = Math.abs(Math.abs(n) - Math.abs(old));
            old = n;
        }
        Arrays.sort(jiff);
        double d = 0;
        for (int i = 0; i < jiff.length; i++) {
            double empirical = (i + 1) / (double) jiff.length;
            d = Math.max(d, Math.abs(empirical - jiff[i]));
        }
        return (int) (d / 4.0d);
    }

    /** The four "robotic" movement counters relative to the first step. */
    static int[] robotic(double[] v) {
        double old = v[0];
        double first = Math.abs(v[0] - v[1]);
        int robotized = 0;
        int machine = 0;
        int constant = 0;
        int aggressive = 0;
        for (double d : v) {
            double change = Math.abs(d - old);
            double robot = Math.abs(change - first);
            if (robot < 2 && change > 2.5) {
                robotized++;
            }
            if (robot < 0.99 && change > 4) {
                machine++;
            }
            if (robot < 0.02 && change > 3) {
                constant++;
            }
            if (robot < 2 && change > 3) {
                aggressive++;
            }
            old = d;
        }
        return new int[]{robotized, machine, constant, aggressive};
    }
}
