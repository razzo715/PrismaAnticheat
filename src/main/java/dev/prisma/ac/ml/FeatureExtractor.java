package dev.prisma.ac.ml;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Extracts the feature vector from a window of rotations.
 *
 * The feature set comes from MX (StatisticML): kurtosis, IQR, Shannon
 * entropy, distinct values, deviation of the finite differences. They are good
 * features, that was not MX's problem.
 *
 * WARNING: these formulas must stay IDENTICAL to those in
 * tools/train_model.py. If you change a definition here and not there, the trained
 * model sees numbers different from the ones it was trained on and the
 * predictions become random without any error telling you.
 */
public final class FeatureExtractor {

    /** How many rotations are needed for one vector. */
    public static final int WINDOW = 40;
    /** How many features it produces. */
    public static final int FEATURES = 10;

    public static final String[] NAMES = {
            "mean", "std", "cv", "iqr", "entropy",
            "distinctRatio", "skewness", "kurtosis", "jiff3Std", "ratioCv"
    };

    private FeatureExtractor() {
    }

    /**
     * @param magnitudes magnitude of the movement of each tick: sqrt(dYaw^2 + dPitch^2)
     */
    public static double[] extract(List<Double> magnitudes) {
        int n = magnitudes.size();
        double[] out = new double[FEATURES];
        if (n < 4) {
            return out;
        }

        double mean = mean(magnitudes);
        double std = std(magnitudes, mean);

        out[0] = mean;
        out[1] = std;
        out[2] = mean > 0.0 ? std / mean : 0.0;
        out[3] = iqr(magnitudes);
        out[4] = entropy(magnitudes);
        out[5] = distinctRatio(magnitudes);
        out[6] = moment(magnitudes, mean, std, 3);
        out[7] = moment(magnitudes, mean, std, 4);
        out[8] = jiffStd(magnitudes, 3);
        out[9] = ratioCv(magnitudes);
        return out;
    }

    static double mean(List<Double> data) {
        double sum = 0.0;
        for (double value : data) {
            sum += value;
        }
        return sum / data.size();
    }

    static double std(List<Double> data, double mean) {
        double sum = 0.0;
        for (double value : data) {
            double diff = value - mean;
            sum += diff * diff;
        }
        return Math.sqrt(sum / data.size());
    }

    /** Interquartile range, with truncated indices: same definition as the training. */
    static double iqr(List<Double> data) {
        List<Double> sorted = new ArrayList<>(data);
        Collections.sort(sorted);
        int n = sorted.size();
        return sorted.get((int) (n * 0.75)) - sorted.get((int) (n * 0.25));
    }

    /** Shannon entropy on the values rounded to 3 decimals. */
    static double entropy(List<Double> data) {
        Map<Long, Integer> counts = new HashMap<>();
        for (double value : data) {
            long key = Math.round(value * 1000.0);
            counts.merge(key, 1, Integer::sum);
        }
        double total = data.size();
        double result = 0.0;
        for (int count : counts.values()) {
            double p = count / total;
            result -= p * (Math.log(p) / Math.log(2.0));
        }
        return result;
    }

    static double distinctRatio(List<Double> data) {
        Map<Long, Integer> counts = new HashMap<>();
        for (double value : data) {
            counts.merge(Math.round(value * 1000.0), 1, Integer::sum);
        }
        return (double) counts.size() / data.size();
    }

    /** Standardized moment of order k (3 = skewness, 4 = kurtosis). */
    static double moment(List<Double> data, double mean, double std, int order) {
        if (std <= 0.0) {
            return 0.0;
        }
        double sum = 0.0;
        for (double value : data) {
            sum += Math.pow((value - mean) / std, order);
        }
        return sum / data.size();
    }

    /** Standard deviation of the absolute finite differences of order "depth". */
    static double jiffStd(List<Double> data, int depth) {
        List<Double> current = new ArrayList<>(data);
        for (int step = 0; step < depth; step++) {
            List<Double> next = new ArrayList<>(Math.max(current.size() - 1, 0));
            for (int i = 1; i < current.size(); i++) {
                next.add(Math.abs(Math.abs(current.get(i)) - Math.abs(current.get(i - 1))));
            }
            current = next;
            if (current.size() < 2) {
                return 0.0;
            }
        }
        return std(current, mean(current));
    }

    /** Coefficient of variation of the ratios between consecutive movements. */
    static double ratioCv(List<Double> data) {
        List<Double> ratios = new ArrayList<>();
        for (int i = 1; i < data.size(); i++) {
            double previous = data.get(i - 1);
            if (previous > 1e-6) {
                ratios.add(data.get(i) / previous);
            }
        }
        if (ratios.size() < 2) {
            return 0.0;
        }
        double mean = mean(ratios);
        return mean > 0.0 ? std(ratios, mean) / mean : 0.0;
    }
}
