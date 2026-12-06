package dev.prisma.ac.ml.rnn;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

/**
 * v10: MX's neural network for aim, inference only.
 *
 * <h3>Where it comes from</h3>
 * MX Anticheat 5.4 (Unlicense license, public domain) contains a recurrent
 * network already trained on rotations of real players and of cheaters:
 * two layers of 48-unit bidirectional LSTMs with LayerNorm, attention over
 * time and a logistic output. The weights (m1-rnn.dat, 127 thousand training
 * steps) are in the jar as {@code ml/mx-aim-rnn.dat}, in MX's original
 * format. Here there is only the part needed to use it: no training, no
 * optimizer.
 *
 * <h3>What we verified</h3>
 * The bench compares it with MX's original code: the same probability down
 * to the bit on thousands of sequences. Then we tried it on simulated
 * rotations (human with mouse quantization, delay, noise, flicks;
 * constant, interpolating, aim-assist and lock-on aimbots):
 * <pre>
 *                          windows above threshold (0.91)
 *                         human     aimbot (various)
 *   original MX            9%        22-41%
 *   human 2-3x faster      44-49%    <- an avalanche of false positives
 * </pre>
 * The reason lies in the input features: MX's "kurtosis" and Kolmogorov
 * test grow with the mean speed, so the network on its own is mostly a
 * "turns fast" detector. That's why {@link #normalize} brings every window
 * back to the same mean speed before passing it to the network: the shape
 * stays, the speed disappears. With normalization to 1.5 degrees/tick the
 * human drops to 1-4% of the windows at any speed, and the check (3 windows
 * out of 5) flags none of 300 simulated ones.
 */
public final class RnnModel {

    public static final String RESOURCE = "/ml/mx-aim-rnn.dat";

    private static final int MAGIC = 0x524E4E36;
    private static final int VERSION = 6;

    private static final int INPUT_RAW = 0;
    private static final int INPUT_STAT = 1;
    private static final int INPUT_HYBRID = 2;

    private static final int POOL_LAST = 0;
    private static final int POOL_MEAN = 1;
    private static final int POOL_MAX = 2;
    private static final int POOL_ATTENTION = 3;

    private final int inputSize;
    private final int hidden;
    private final int inputMode;
    private final int poolMode;
    private final double[] embYaw;
    private final double[] embPitch;
    private final double[] embBias;
    private final Lstm[] forward;
    private final Lstm[] backward;
    private final double[] attnW;
    private final double attnB;
    private final double[] headV;
    private final double headB;
    private final double threshold;
    private final int parameters;

    private RnnModel(DataInputStream in) throws IOException {
        if (in.readInt() != MAGIC || in.readInt() != VERSION) {
            throw new IOException(dev.prisma.ac.gui.Lang.t("non e' un modello RNN v6 di MX", "not an MX RNN v6 model"));
        }
        this.inputSize = in.readInt();
        this.hidden = in.readInt();
        int layers = in.readInt();
        boolean bidirectional = in.readBoolean();
        if (inputSize != RnnFeatures.SIZE || hidden < 1 || hidden > 1024 || layers < 1 || layers > 8) {
            throw new IOException(dev.prisma.ac.gui.Lang.t("architettura inattesa: in=", "unexpected architecture: in=") + inputSize + " hidden=" + hidden + dev.prisma.ac.gui.Lang.t(" strati=", " layers=") + layers);
        }
        this.inputMode = in.readInt();
        this.poolMode = in.readInt();
        if (inputMode < INPUT_RAW || inputMode > INPUT_HYBRID || poolMode < POOL_LAST || poolMode > POOL_ATTENTION) {
            throw new IOException(dev.prisma.ac.gui.Lang.t("modalita' sconosciuta: ingresso=", "unknown mode: input=") + inputMode + " pooling=" + poolMode);
        }
        // training hyperparameters: not needed for inference
        for (int i = 0; i < 6; i++) {
            in.readDouble();
        }
        in.readInt();
        in.readLong();
        in.readLong();

        this.embYaw = array(in, inputSize);
        this.embPitch = array(in, inputSize);
        this.embBias = array(in, inputSize);

        if (in.readInt() != layers || in.readBoolean() != bidirectional) {
            throw new IOException(dev.prisma.ac.gui.Lang.t("encoder incoerente con l'intestazione", "encoder inconsistent with the header"));
        }
        this.forward = new Lstm[layers];
        this.backward = bidirectional ? new Lstm[layers] : null;
        int count = 3 * inputSize;
        for (int l = 0; l < layers; l++) {
            int in0 = l == 0 ? inputSize : (bidirectional ? hidden * 2 : hidden);
            forward[l] = new Lstm(in, in0, hidden);
            count += forward[l].parameters();
            if (bidirectional) {
                backward[l] = new Lstm(in, in0, hidden);
                count += backward[l].parameters();
            }
        }
        int out = bidirectional ? hidden * 2 : hidden;
        this.attnW = array(in, out);
        this.attnB = in.readDouble();
        this.headV = array(in, out);
        this.headB = in.readDouble();
        double t;
        try {
            t = in.readDouble();
        } catch (EOFException old) {
            t = 0.60;
        }
        this.threshold = Math.max(0.0, Math.min(1.0, t));
        this.parameters = count + 2 * out + 2;
    }

    /** Loads the weights. A broken file or one from another version does NOT pass silently. */
    public static RnnModel load(InputStream stream) throws IOException {
        if (stream == null) {
            throw new IOException(dev.prisma.ac.gui.Lang.t("file del modello mancante", "model file missing"));
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(stream))) {
            RnnModel model = new RnnModel(in);
            if (in.read() != -1) {
                throw new IOException(dev.prisma.ac.gui.Lang.t("dati in piu' in coda al modello", "extra data at the end of the model"));
            }
            return model;
        }
    }

    /** The model bundled in the jar. */
    public static RnnModel loadBundled() throws IOException {
        return load(RnnModel.class.getResourceAsStream(RESOURCE));
    }

    private static double[] array(DataInputStream in, int expected) throws IOException {
        int n = in.readInt();
        if (n != expected) {
            throw new IOException(dev.prisma.ac.gui.Lang.t("vettore di ", "vector of ") + n + dev.prisma.ac.gui.Lang.t(" pesi, attesi ", " weights, expected ") + expected);
        }
        double[] a = new double[n];
        for (int i = 0; i < n; i++) {
            a[i] = in.readDouble();
            if (Double.isNaN(a[i]) || Double.isInfinite(a[i])) {
                throw new IOException(dev.prisma.ac.gui.Lang.t("peso non valido", "invalid weight"));
            }
        }
        return a;
    }

    /** The threshold chosen during training (0.911 for MX's model). */
    public double getThreshold() {
        return threshold;
    }

    public int getParameters() {
        return parameters;
    }

    /**
     * Probability that the sequence belongs to a cheater, exactly as MX
     * computes it (0 with fewer than two rotations).
     *
     * @param yaw   delta yaw per rotation
     * @param pitch delta pitch per rotation
     */
    public double probability(double[] yaw, double[] pitch) {
        int length = Math.min(yaw.length, pitch.length);
        if (length < 2) {
            return 0.0;
        }
        RnnFeatures.Sequence seq = prepare(yaw, pitch, length);
        if (seq.x.length < 2) {
            return 0.5;
        }
        double[][] h = seq.x;
        for (int l = 0; l < forward.length; l++) {
            double[][] f = forward[l].run(h, false);
            if (backward == null) {
                h = f;
                continue;
            }
            double[][] b = backward[l].run(h, true);
            double[][] joined = new double[f.length][hidden * 2];
            for (int t = 0; t < f.length; t++) {
                System.arraycopy(f[t], 0, joined[t], 0, hidden);
                System.arraycopy(b[t], 0, joined[t], hidden, hidden);
            }
            h = joined;
        }
        double[] pooled = pool(h, seq.mask);
        double logit = headB;
        for (int i = 0; i < headV.length; i++) {
            logit += pooled[i] * headV[i];
        }
        logit = Math.max(-500.0, Math.min(500.0, logit));
        return 1.0 / (1.0 + Math.exp(-logit));
    }

    /**
     * Brings the sequence to a fixed mean speed (degrees per rotation).
     * The proportions between one step and the next, the duplicates and the
     * shape stay identical; only the scale disappears. {@code target <= 0}: no
     * change.
     *
     * @return false if the sequence is almost still (no point in scaling it up)
     */
    public static boolean normalize(double[] yaw, double[] pitch, double target) {
        if (target <= 0.0) {
            return true;
        }
        int n = Math.min(yaw.length, pitch.length);
        double mean = 0.0;
        for (int i = 0; i < n; i++) {
            mean += Math.hypot(yaw[i], pitch[i]);
        }
        mean /= Math.max(1, n);
        if (mean < 0.05) {
            return false;
        }
        double k = target / mean;
        for (int i = 0; i < n; i++) {
            yaw[i] *= k;
            pitch[i] *= k;
        }
        return true;
    }

    private RnnFeatures.Sequence prepare(double[] yaw, double[] pitch, int length) {
        boolean stat = inputMode == INPUT_STAT || (inputMode == INPUT_HYBRID && length >= 40);
        if (stat) {
            return RnnFeatures.statistical(yaw, pitch, length);
        }
        double[][] x = new double[length][inputSize];
        double[] mask = new double[length];
        for (int t = 0; t < length; t++) {
            double vy = Math.tanh(yaw[t] / 100.0);
            double vp = Math.tanh(pitch[t] / 100.0);
            for (int i = 0; i < inputSize; i++) {
                x[t][i] = vy * embYaw[i] + vp * embPitch[i] + embBias[i];
            }
            mask[t] = 1.0;
        }
        return new RnnFeatures.Sequence(x, mask);
    }

    private double[] pool(double[][] h, double[] mask) {
        int size = h[0].length;
        int steps = h.length;
        double[] pooled = new double[size];
        switch (poolMode) {
            case POOL_LAST: {
                int last = -1;
                for (int t = steps - 1; t >= 0; t--) {
                    if (mask[t] > 0.5) {
                        last = t;
                        break;
                    }
                }
                System.arraycopy(h[last < 0 ? steps - 1 : last], 0, pooled, 0, size);
                return pooled;
            }
            case POOL_MEAN: {
                double count = 0.0;
                for (int t = 0; t < steps; t++) {
                    if (mask[t] > 0.5) {
                        for (int i = 0; i < size; i++) {
                            pooled[i] += h[t][i];
                        }
                        count += 1.0;
                    }
                }
                if (count > 0) {
                    for (int i = 0; i < size; i++) {
                        pooled[i] /= count;
                    }
                }
                return pooled;
            }
            case POOL_MAX: {
                java.util.Arrays.fill(pooled, Double.NEGATIVE_INFINITY);
                for (int t = 0; t < steps; t++) {
                    if (mask[t] <= 0.5) {
                        continue;
                    }
                    for (int i = 0; i < size; i++) {
                        if (h[t][i] > pooled[i]) {
                            pooled[i] = h[t][i];
                        }
                    }
                }
                for (int i = 0; i < size; i++) {
                    if (Double.isInfinite(pooled[i])) {
                        pooled[i] = 0.0;
                    }
                }
                return pooled;
            }
            default: {
                double[] scores = new double[steps];
                double max = Double.NEGATIVE_INFINITY;
                for (int t = 0; t < steps; t++) {
                    if (mask[t] <= 0.5) {
                        scores[t] = Double.NEGATIVE_INFINITY;
                        continue;
                    }
                    double s = attnB;
                    for (int i = 0; i < size; i++) {
                        s += h[t][i] * attnW[i];
                    }
                    scores[t] = s;
                    if (s > max) {
                        max = s;
                    }
                }
                double sum = 0.0;
                double[] a = new double[steps];
                for (int t = 0; t < steps; t++) {
                    if (mask[t] <= 0.5) {
                        continue;
                    }
                    a[t] = Math.exp(scores[t] - max);
                    sum += a[t];
                }
                double inv = 1.0 / (sum + 1e-10);
                for (int t = 0; t < steps; t++) {
                    a[t] *= inv;
                }
                for (int t = 0; t < steps; t++) {
                    if (a[t] == 0.0) {
                        continue;
                    }
                    for (int i = 0; i < size; i++) {
                        pooled[i] += a[t] * h[t][i];
                    }
                }
                return pooled;
            }
        }
    }

    /** An LSTM layer with LayerNorm on the output (like MX). */
    private static final class Lstm {
        private final int in;
        private final int hidden;
        // gates: 0 = forget, 1 = input, 2 = candidate, 3 = output
        private final double[][] w = new double[4][];
        private final double[][] u = new double[4][];
        private final double[][] b = new double[4][];
        private final double[] gamma;
        private final double[] beta;

        Lstm(DataInputStream stream, int in, int hidden) throws IOException {
            this.in = in;
            this.hidden = hidden;
            for (int g = 0; g < 4; g++) {
                w[g] = array(stream, hidden * in);
            }
            for (int g = 0; g < 4; g++) {
                u[g] = array(stream, hidden * hidden);
            }
            for (int g = 0; g < 4; g++) {
                b[g] = array(stream, hidden);
            }
            this.gamma = array(stream, hidden);
            this.beta = array(stream, hidden);
        }

        int parameters() {
            return 4 * (hidden * in + hidden * hidden + hidden) + 2 * hidden;
        }

        double[][] run(double[][] x, boolean reverse) {
            int steps = x.length;
            double[][] out = new double[steps][];
            double[] h = new double[hidden];
            double[] c = new double[hidden];
            double[] f = new double[hidden];
            double[] i = new double[hidden];
            double[] g = new double[hidden];
            double[] o = new double[hidden];
            double[] pre = new double[hidden];
            for (int s = 0; s < steps; s++) {
                int t = reverse ? steps - 1 - s : s;
                gate(x[t], h, 0, f, false);
                gate(x[t], h, 1, i, false);
                gate(x[t], h, 2, g, true);
                gate(x[t], h, 3, o, false);
                for (int k = 0; k < hidden; k++) {
                    c[k] = f[k] * c[k] + i[k] * g[k];
                    pre[k] = o[k] * Math.tanh(c[k]);
                }
                double[] now = layerNorm(pre);
                out[t] = now;
                System.arraycopy(now, 0, h, 0, hidden);
            }
            return out;
        }

        private void gate(double[] x, double[] h, int which, double[] out, boolean tanh) {
            double[] wg = w[which];
            double[] ug = u[which];
            double[] bg = b[which];
            for (int n = 0; n < hidden; n++) {
                double sum = bg[n];
                int wo = n * in;
                for (int k = 0; k < in; k++) {
                    sum += wg[wo + k] * x[k];
                }
                int uo = n * hidden;
                for (int k = 0; k < hidden; k++) {
                    sum += ug[uo + k] * h[k];
                }
                if (sum > 50.0) {
                    sum = 50.0;
                } else if (sum < -50.0) {
                    sum = -50.0;
                }
                out[n] = tanh ? Math.tanh(sum) : 1.0 / (1.0 + Math.exp(-sum));
            }
        }

        private double[] layerNorm(double[] x) {
            int n = x.length;
            double mean = 0.0;
            for (double v : x) {
                mean += v;
            }
            mean /= n;
            double var = 0.0;
            for (double v : x) {
                double d = v - mean;
                var += d * d;
            }
            var /= n;
            double inv = 1.0 / Math.sqrt(var + 1e-5);
            double[] out = new double[n];
            for (int k = 0; k < n; k++) {
                out[k] = gamma[k] * ((x[k] - mean) * inv) + beta[k];
            }
            return out;
        }
    }
}
