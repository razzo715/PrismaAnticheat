package dev.prisma.ac.ml;

import dev.prisma.ac.platform.YamlConfigView;

import java.io.File;
import java.util.List;
import java.util.logging.Logger;

/**
 * Logistic regression loaded from file.
 *
 * <h3>Why I didn't copy MX's ML</h3>
 * MX ships with modules whose weights are already trained (M1..M5, RNN1). They
 * were derived from the dataset of whoever wrote MX: their servers, their
 * players, the cheats that run there. On another server those weights describe
 * a population that isn't yours, and you have no way to retrain them because
 * the training pipeline isn't in the repository. It's a black box that
 * you can neither verify nor fix.
 *
 * <h3>What we do instead</h3>
 * A simple linear model, trained on YOUR data recorded with
 * /prisma record, saved in a readable file. Four practical consequences:
 * <ul>
 *   <li>you can retrain it when the server's population changes;</li>
 *   <li>the weights are readable, so you see which feature is deciding;</li>
 *   <li>without the file the check stays off instead of guessing; the jar carries a starting model (one honest
 *       player's recordings), copied only when the server has no model.yml, see {@link #installDefault};</li>
 *   <li>training measures the false flags and the cheats caught on recordings it did not train on, so
 *       you know how much it's worth.</li>
 * </ul>
 * The weights are calibrated by tools/train_model.py: the logit of a block is already the log
 * of P(block | cheat) / P(block | honest), which {@code AimModelCheck} adds up.
 * A logistic regression isn't a neural network, but with ten well-built
 * features and a few thousand samples it's almost always the right
 * compromise: what it loses in power it gains in controllability.
 */
public final class AimModel {

    /** The starting model in the jar, made by tools/train_model.py on the recordings of one honest player. */
    public static final String RESOURCE = "model.yml";

    private boolean loaded;
    private double[] weights;
    private double[] featureMean;
    private double[] featureStd;
    private double bias;

    public void load(File file, Logger logger) {
        this.loaded = false;
        if (!file.exists()) {
            logger.info(dev.prisma.ac.gui.Lang.t("Nessun model.yml: il check 'model' resta spento. ", "No model.yml: the 'model' check stays off. ")
                    + dev.prisma.ac.gui.Lang.t("Registra con /prisma record e addestra con tools/train_model.py", "Record with /prisma record and train with tools/train_model.py"));
            return;
        }

        YamlConfigView config;
        try (java.io.Reader in = new java.io.InputStreamReader(new java.io.FileInputStream(file),
                java.nio.charset.StandardCharsets.UTF_8)) {
            config = YamlConfigView.load(in);
        } catch (Exception unreadable) {
            logger.warning("model.yml: " + unreadable);
            return;
        }
        List<Double> rawWeights = doubles(config.getStringList("weights"));
        List<Double> rawMean = doubles(config.getStringList("mean"));
        List<Double> rawStd = doubles(config.getStringList("std"));

        if (rawWeights.size() != FeatureExtractor.FEATURES
                || rawMean.size() != FeatureExtractor.FEATURES
                || rawStd.size() != FeatureExtractor.FEATURES) {
            logger.warning(dev.prisma.ac.gui.Lang.t("model.yml non combacia con l'estrattore (", "model.yml does not match the extractor (")
                    + rawWeights.size() + dev.prisma.ac.gui.Lang.t(" pesi, ne servono ", " weights, expected ") + FeatureExtractor.FEATURES
                    + dev.prisma.ac.gui.Lang.t("). Il check 'model' resta spento.", "). The 'model' check stays off."));
            return;
        }

        this.weights = toArray(rawWeights);
        this.featureMean = toArray(rawMean);
        this.featureStd = toArray(rawStd);
        this.bias = config.getDouble("bias", 0.0);
        this.loaded = true;

        logger.info(dev.prisma.ac.gui.Lang.t("Modello caricato, addestrato su ", "Model loaded, trained on ")
                + config.getInt("samples", 0) + dev.prisma.ac.gui.Lang.t(" blocchi.", " blocks.")
                + (isBundled(file) ? dev.prisma.ac.gui.Lang.t(
                        " E' il modello di partenza del jar, addestrato su un solo giocatore onesto: meglio riaddestrarlo"
                                + " sui tuoi giocatori con /prisma record e tools/train_model.py.",
                        " It is the starting model from the jar, trained on one honest player only: better retrain it"
                                + " on your players with /prisma record and tools/train_model.py.") : ""));
    }

    /**
     * Copies the starting model in the jar to {@code folder/model.yml} when the server has none. A model.yml already
     * there (the admin's, or a retrained one) is never replaced. Returns true when it copied.
     */
    public static boolean installDefault(File folder, Logger logger) {
        File target = new File(folder, RESOURCE);
        if (target.exists()) {
            return false;
        }
        try (java.io.InputStream in = AimModel.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) {
                return false;
            }
            if (!folder.isDirectory() && !folder.mkdirs()) {
                logger.warning("model.yml: cannot create " + folder);
                return false;
            }
            // no REPLACE_EXISTING: a file that appeared in the meantime stays
            java.nio.file.Files.copy(in, target.toPath());
            return true;
        } catch (Exception broken) {
            logger.warning("model.yml: " + broken);
            return false;
        }
    }

    /** true if the file is the starting model of the jar, byte for byte. */
    static boolean isBundled(File file) {
        try (java.io.InputStream in = AimModel.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            return in != null
                    && java.util.Arrays.equals(in.readAllBytes(), java.nio.file.Files.readAllBytes(file.toPath()));
        } catch (Exception unreadable) {
            return false;
        }
    }

    private static List<Double> doubles(List<String> values) {
        List<Double> out = new java.util.ArrayList<>(values.size());
        for (String v : values) {
            try {
                out.add(Double.parseDouble(v));
            } catch (NumberFormatException skip) {
                // not a number: left out
            }
        }
        return out;
    }

    private double[] toArray(List<Double> list) {
        double[] array = new double[list.size()];
        for (int i = 0; i < list.size(); i++) {
            array[i] = list.get(i);
        }
        return array;
    }

    /**
     * log(p / (1 - p)) of the window: above 0 it looks like a cheat, below 0 like an honest player, near 0
     * it says nothing. tools/train_model.py adds up the same terms in the same order.
     */
    public double logit(double[] features) {
        double sum = bias;
        for (int i = 0; i < weights.length; i++) {
            double std = featureStd[i] <= 0.0 ? 1.0 : featureStd[i];
            double normalized = (features[i] - featureMean[i]) / std;
            sum += weights[i] * normalized;
        }
        return sum;
    }

    /** Probability that the window belongs to a cheat, between 0 and 1. */
    public double score(double[] features) {
        return 1.0 / (1.0 + Math.exp(-logit(features)));
    }

    /** Which feature pushed most toward suspicion. Used for debugging. */
    public String explain(double[] features) {
        int best = 0;
        double bestContribution = 0.0;
        for (int i = 0; i < weights.length; i++) {
            double std = featureStd[i] <= 0.0 ? 1.0 : featureStd[i];
            double contribution = weights[i] * ((features[i] - featureMean[i]) / std);
            if (contribution > bestContribution) {
                bestContribution = contribution;
                best = i;
            }
        }
        return FeatureExtractor.NAMES[best] + "="
                + Math.round(features[best] * 1000.0) / 1000.0;
    }

    public boolean isLoaded() {
        return loaded;
    }
}
