package sim;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipException;

/**
 * the reader of the aim recordings made by the aimrec client mod (folder {@code aimrec/}, files
 * {@code aim-*.csv.gz}). The mod only writes down what happened, frame by frame; every measure is computed here.
 *
 * <p>Per file it prints the reaction time to a target that reverses its strafe, the flicks (peak speed, duration,
 * shape), the overshoot past the target box and the time to come back inside, the tracking error while the target
 * strafes, the clicks (intervals, CPS, full-charge hits) and the jitter while resting on the target. The
 * definitions are next to each constant below.
 *
 * <p>Angles are in degrees, times in ms. The "hand" is the rotation the mouse made: a turn in a frame without
 * mouse movement (a server teleport, for one) is left out of the hand path and counted in the data-quality line.
 * A pause longer than {@link #GAP_MS} (game paused, a lag spike) or an open screen splits the file in pieces, and
 * no measure spans two pieces.
 *
 * <pre>
 *   ./gradlew bancoMira --args="path/to/aim-2026-11-20_21-15-03.csv.gz"   one file
 *   ./gradlew bancoMira --args="path/to/.minecraft/prisma-aim"             every file in the folder
 *   ./gradlew bancoMira --args="--esempio build/aim-esempio.csv.gz"        writes a synthetic file and reads it
 * </pre>
 */
public final class MiraSim {
    // ------------------------------------------------------------------ definitions

    /** Hand speed: rotation over a window this long (centered for flicks and rest, trailing for reactions). */
    static final double HAND_WINDOW_MS = 30;
    /** Target speed across the view: change of the yaw that looks at its center, over a centered window this long. */
    static final double TARGET_WINDOW_MS = 50;
    /** A pause longer than this splits the file in pieces. */
    static final double GAP_MS = 100;

    /** Reaction: the target's lateral speed changes sign, after and before being at least this fast (blocks/s) ... */
    static final double REV_SPEED = 1.0;
    /** ... within this long of the reversal; two reversals closer than this count once. */
    static final double REV_SIDE_MS = 300;
    /** Only when the crosshair is this close to the box in yaw at the reversal: the player was aiming at it. */
    static final double REV_NEAR_DEG = 5;
    /** The hand answers when it turns the new way at least this fast (trailing window) ... */
    static final double REACT_SPEED = 15;
    /** ... within this long. The onset is the first frame of that movement ... */
    static final double REACT_MAX_MS = 1000;
    /** ... where frames without movement, for less than this, still belong to the same movement. */
    static final double STILL_MS = 20;

    /** Flick: hand speed above this (degrees/s) ... */
    static final double FLICK_FROM = 30;
    /** ... with a peak of at least this. */
    static final double FLICK_PEAK = 200;
    /** A flick goes toward the target when its direction is within about 45 degrees of the center error at its start. */
    static final double TOWARD_COS = 0.7;
    /** Overshoot is looked for during a flick toward the target and this long after it ... */
    static final double OVER_AFTER_MS = 300;
    /** ... and the way back inside the box up to this long after leaving it on the far side. */
    static final double BACK_MAX_MS = 1000;

    /** Tracking: frames where the target moves across the view at least this fast (blocks/s). */
    static final double STRAFE_SPEED = 1.0;
    /** Presses further apart than this are not one burst: no interval between them. */
    static final double CLICK_GAP_MS = 1000;
    /** A hit with at least this attack charge is a full-charge hit. */
    static final double FULL_CHARGE = 0.9;
    /** Rest: crosshair inside the box and hand slower than this (degrees/s) ... */
    static final double REST_SPEED = 30;
    /** ... for at least this long. */
    static final double REST_MIN_MS = 100;
    /** Jitter: distance of the hand from its own average over a centered window this long, while resting. */
    static final double JITTER_WINDOW_MS = 100;
    /** A small movement while resting: a frame step under this many degrees. */
    static final double SMALL_STEP = 0.5;

    private static final double NS_PER_MS = 1e6;
    private static final long MS_NS = 1_000_000L;

    private MiraSim() {
    }

    // ------------------------------------------------------------------ reading

    /** One event row: attack or use key down/up, an attack sent ("hit", "stab") or a swing that hit nothing ("miss"). */
    record Event(long t, String what, int eid, String kind, String arg) {
    }

    /** One file, read: the frame columns as arrays, the events as a list. */
    static final class Recording {
        final String name;
        String mode = "?";
        int n;
        long[] t = new long[0];            // ns since the file started
        double[] yaw = new double[0];      // after this frame's mouse movement
        double[] pitch = new double[0];
        boolean[] mouse = new boolean[0];  // the mouse moved in this frame (raw dx or dy not 0)
        boolean[] gui = new boolean[0];    // a screen was open
        boolean[] cine = new boolean[0];   // cinematic camera
        int[] tid = new int[0];            // target number in this file, 0 = no target
        double[] hdist = new double[0];    // horizontal distance from the player to the target, blocks
        double[] tyc = new double[0];      // yaw error to the box center (needed - current)
        double[] tpc = new double[0];      // pitch error to the box center
        double[] tye = new double[0];      // yaw error to the box edge, 0 inside
        double[] tpe = new double[0];      // pitch error to the box edge, 0 inside
        double fpsSum;
        double sens = Double.NaN;
        boolean sensChanged;
        int rawFrames;
        final List<Event> events = new ArrayList<>();
        int badLines;
        boolean truncated;

        Recording(String name) {
            this.name = name;
        }

        private void grow() {
            int size = Math.max(4096, n * 2);
            t = Arrays.copyOf(t, size);
            yaw = Arrays.copyOf(yaw, size);
            pitch = Arrays.copyOf(pitch, size);
            mouse = Arrays.copyOf(mouse, size);
            gui = Arrays.copyOf(gui, size);
            cine = Arrays.copyOf(cine, size);
            tid = Arrays.copyOf(tid, size);
            hdist = Arrays.copyOf(hdist, size);
            tyc = Arrays.copyOf(tyc, size);
            tpc = Arrays.copyOf(tpc, size);
            tye = Arrays.copyOf(tye, size);
            tpe = Arrays.copyOf(tpe, size);
        }

        private void frame(String[] f, Columns c) {
            long time = Long.parseLong(f[c.t]);
            if (n > 0 && time < t[n - 1]) {
                throw new IllegalArgumentException("time goes back");
            }
            if (n == t.length) {
                grow();
            }
            int i = n;
            t[i] = time;
            yaw[i] = Double.parseDouble(f[c.yaw]);
            pitch[i] = Double.parseDouble(f[c.pitch]);
            mouse[i] = Double.parseDouble(f[c.dx]) != 0 || Double.parseDouble(f[c.dy]) != 0;
            gui[i] = "1".equals(f[c.gui]);
            cine[i] = "1".equals(f[c.cine]);
            if (f[c.tid].isEmpty()) {
                tid[i] = 0;
                hdist[i] = tyc[i] = tpc[i] = tye[i] = tpe[i] = Double.NaN;
            } else {
                tid[i] = Integer.parseInt(f[c.tid]);
                hdist[i] = Math.hypot(Double.parseDouble(f[c.tx]) - Double.parseDouble(f[c.px]),
                        Double.parseDouble(f[c.tz]) - Double.parseDouble(f[c.pz]));
                tyc[i] = Double.parseDouble(f[c.tyc]);
                tpc[i] = Double.parseDouble(f[c.tpc]);
                tye[i] = Double.parseDouble(f[c.tye]);
                tpe[i] = Double.parseDouble(f[c.tpe]);
            }
            double s = Double.parseDouble(f[c.sens]);
            fpsSum += Double.parseDouble(f[c.fps]);
            if (Double.isNaN(sens)) {
                sens = s;
            } else if (s != sens) {
                sensChanged = true;
            }
            if ("1".equals(f[c.raw])) {
                rawFrames++;
            }
            n = i + 1;
        }

        private void event(String[] f, Columns c) {
            events.add(new Event(Long.parseLong(f[c.t]), f[c.ev],
                    f[c.eid].isEmpty() ? 0 : Integer.parseInt(f[c.eid]), f[c.ek], f[c.arg]));
        }
    }

    /** Column positions, found by name in the header (the mod adds new columns only at the end). */
    private static final class Columns {
        final int k, t, fps, gui, dx, dy, sens, raw, cine, yaw, pitch, px, pz, tid, tx, tz, tyc, tpc, tye, tpe,
                ev, eid, ek, arg, count;

        Columns(String[] header) throws IOException {
            Map<String, Integer> at = new HashMap<>();
            for (int i = 0; i < header.length; i++) {
                at.put(header[i].trim(), i);
            }
            k = need(at, "k");
            t = need(at, "t");
            fps = need(at, "fps");
            gui = need(at, "gui");
            dx = need(at, "dx");
            dy = need(at, "dy");
            sens = need(at, "sens");
            raw = need(at, "raw");
            cine = need(at, "cine");
            yaw = need(at, "yaw");
            pitch = need(at, "pitch");
            px = need(at, "px");
            pz = need(at, "pz");
            tid = need(at, "tid");
            tx = need(at, "tx");
            tz = need(at, "tz");
            tyc = need(at, "tyc");
            tpc = need(at, "tpc");
            tye = need(at, "tye");
            tpe = need(at, "tpe");
            ev = need(at, "ev");
            eid = need(at, "eid");
            ek = need(at, "ek");
            arg = need(at, "arg");
            count = header.length;
        }

        private static int need(Map<String, Integer> at, String name) throws IOException {
            Integer i = at.get(name);
            if (i == null) {
                throw new IOException("column missing from the header: " + name);
            }
            return i;
        }
    }

    /** Reads a .csv or .csv.gz file. A gzip cut short (game closed badly) is read as far as it goes. */
    static Recording read(Path file) throws IOException {
        String name = file.getFileName().toString();
        try (InputStream raw = Files.newInputStream(file)) {
            if (!name.endsWith(".gz")) {
                return read(name, reader(raw));
            }
            GzipEnd in;
            try {
                in = new GzipEnd(new GZIPInputStream(raw, 1 << 16));
            } catch (EOFException e) {
                Recording empty = new Recording(name);
                empty.truncated = true;
                return empty;
            }
            Recording rec = read(name, reader(in));
            rec.truncated |= in.cut;
            return rec;
        }
    }

    private static BufferedReader reader(InputStream in) {
        return new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 1 << 16);
    }

    /**
     * Ends a gzip stream cut short where its data ends, instead of throwing: the reader above would otherwise lose
     * the lines already inflated in its buffer. The last line, cut in half, is then counted as unreadable.
     */
    private static final class GzipEnd extends FilterInputStream {
        boolean cut;

        GzipEnd(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            if (cut) {
                return -1;
            }
            try {
                return super.read();
            } catch (EOFException | ZipException e) {
                cut = true;
                return -1;
            }
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (cut) {
                return -1;
            }
            try {
                return super.read(b, off, len);
            } catch (EOFException | ZipException e) {
                cut = true;
                return -1;
            }
        }
    }

    static Recording read(String name, BufferedReader in) throws IOException {
        Recording rec = new Recording(name);
        Columns c = null;
        try {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isEmpty()) {
                    continue;
                }
                if (line.charAt(0) == '#') {
                    for (String part : line.substring(1).trim().split(" ")) {
                        if (part.startsWith("mode=")) {
                            rec.mode = part.substring(5);
                        }
                    }
                    continue;
                }
                String[] f = line.split(",", -1);
                if (c == null) {
                    c = new Columns(f);
                    continue;
                }
                try {
                    if (f.length < c.count) {
                        throw new IllegalArgumentException("short line");
                    }
                    if ("f".equals(f[c.k])) {
                        rec.frame(f, c);
                    } else if ("e".equals(f[c.k])) {
                        rec.event(f, c);
                    } else {
                        rec.badLines++;
                    }
                } catch (RuntimeException e) {
                    rec.badLines++;
                }
            }
        } catch (EOFException | ZipException e) {
            rec.truncated = true;
        }
        return rec;
    }

    // ------------------------------------------------------------------ analysis

    record Flick(double peak, double ms, double shape, double amplitude, boolean toward) {
    }

    /** Everything measured on one file. */
    static final class Report {
        final Recording rec;
        double seconds;
        int turned;
        int foreign;
        int reversals;
        int anticipated;
        int noResponse;
        final List<Double> reactionMs = new ArrayList<>();
        final List<Flick> flicks = new ArrayList<>();
        int toward;
        final List<Double> overshootDeg = new ArrayList<>();
        final List<Double> backMs = new ArrayList<>();
        int noBack;
        double trackSeconds;
        double[] trackError = new double[0];
        int trackOnBox;
        int presses;
        int maxPerSecond;
        final List<Double> intervalMs = new ArrayList<>();
        final List<Double> holdMs = new ArrayList<>();
        int hits;
        int hitsPlayer;
        int fullCharge;
        int stabs;
        final Map<String, Integer> misses = new TreeMap<>();
        double restSeconds;
        double jitterRms = Double.NaN;
        double smallPerSecond = Double.NaN;

        Report(Recording rec) {
            this.rec = rec;
        }

        int missCount() {
            int sum = 0;
            for (int v : misses.values()) {
                sum += v;
            }
            return sum;
        }

        double cps() {
            double median = pct(sorted(intervalMs), 0.5);
            return median > 0 ? 1000.0 / median : Double.NaN;
        }
    }

    static Report analyze(Recording r) {
        Report out = new Report(r);
        int n = r.n;
        if (n == 0) {
            return out;
        }
        long[] t = r.t;
        out.seconds = (t[n - 1] - t[0]) / 1e9;

        // Pieces and the hand path.
        long gap = (long) (GAP_MS * NS_PER_MS);
        int[] seg = new int[n];
        double[] hy = new double[n];
        double[] hp = new double[n];
        hy[0] = r.yaw[0];
        hp[0] = r.pitch[0];
        for (int i = 1; i < n; i++) {
            boolean split = t[i] - t[i - 1] > gap || r.gui[i] || r.gui[i - 1];
            seg[i] = split ? i : seg[i - 1];
            double dyaw = r.yaw[i] - r.yaw[i - 1];
            double dpitch = r.pitch[i] - r.pitch[i - 1];
            boolean foreign = false;
            if (!split && (dyaw != 0 || dpitch != 0)) {
                out.turned++;
                foreign = !r.mouse[i] && !r.cine[i];
                if (foreign) {
                    out.foreign++;
                }
            }
            if (split || foreign) {
                hy[i] = hy[i - 1];
                hp[i] = hp[i - 1];
            } else {
                hy[i] = hy[i - 1] + dyaw;
                hp[i] = hp[i - 1] + dpitch;
            }
        }
        int[] segEnd = ends(seg);

        // Target pieces: same target, same piece.
        int[] tseg = new int[n];
        for (int i = 0; i < n; i++) {
            tseg[i] = i > 0 && r.tid[i] != 0 && r.tid[i] == r.tid[i - 1] && seg[i] == seg[i - 1] ? tseg[i - 1] : i;
        }
        int[] tsegEnd = ends(tseg);

        // Hand speeds.
        double[] vy = new double[n];
        double[] vp = new double[n];
        double[] speed = new double[n];
        double[] trail = new double[n];
        centered(t, hy, seg, segEnd, HAND_WINDOW_MS / 2 * NS_PER_MS, vy);
        centered(t, hp, seg, segEnd, HAND_WINDOW_MS / 2 * NS_PER_MS, vp);
        for (int i = 0; i < n; i++) {
            speed[i] = Math.hypot(vy[i], vp[i]);
        }
        trailing(t, hy, seg, HAND_WINDOW_MS * NS_PER_MS, trail);

        // Target lateral speed (blocks/s, signed like yaw: positive = the hand must turn to a larger yaw).
        double[] need = new double[n];
        for (int i = 0; i < n; i++) {
            need[i] = r.tid[i] == 0 ? 0 : r.yaw[i] + r.tyc[i];
        }
        double[] lat = new double[n];
        centered(t, need, tseg, tsegEnd, TARGET_WINDOW_MS / 2 * NS_PER_MS, lat);
        for (int i = 0; i < n; i++) {
            lat[i] = r.tid[i] == 0 ? Double.NaN : Math.toRadians(lat[i]) * r.hdist[i];
        }

        reactions(r, out, hy, trail, lat, seg, tseg, tsegEnd);
        flicks(r, out, hy, hp, speed, seg, segEnd, tseg, tsegEnd);
        tracking(r, out, lat, tseg);
        clicks(r, out);
        jitter(r, out, hy, hp, speed, tsegEnd);
        return out;
    }

    /** Reaction to a target that reverses its strafe (see the REV_ and REACT_ constants). */
    private static void reactions(Recording r, Report out, double[] hy, double[] trail, double[] lat,
                                  int[] seg, int[] tseg, int[] tsegEnd) {
        long[] t = r.t;
        double side = REV_SIDE_MS * NS_PER_MS;
        double last = Double.NEGATIVE_INFINITY;
        for (int i = 1; i < r.n; i++) {
            if (tseg[i] == i || Double.isNaN(lat[i]) || Double.isNaN(lat[i - 1])) {
                continue;
            }
            double s0 = Math.signum(lat[i - 1]);
            double dir = Math.signum(lat[i]);
            if (dir == 0 || s0 == dir) {
                continue;
            }
            double t0 = t[i - 1] + (t[i] - t[i - 1]) * (-lat[i - 1]) / (lat[i] - lat[i - 1]);
            if (t0 - last < side) {
                continue;
            }
            boolean before = false;
            for (int j = i - 1; j >= tseg[i] && t0 - t[j] <= side; j--) {
                if (-dir * lat[j] >= REV_SPEED) {
                    before = true;
                    break;
                }
            }
            boolean after = false;
            for (int j = i; j <= tsegEnd[i] && t[j] - t0 <= side; j++) {
                if (dir * lat[j] >= REV_SPEED) {
                    after = true;
                    break;
                }
            }
            if (!before || !after) {
                continue;
            }
            last = t0;
            if (Math.abs(r.tye[i - 1]) > REV_NEAR_DEG) {
                continue;
            }
            out.reversals++;

            int k = -1;
            for (int j = i; j <= tsegEnd[i] && t[j] - t0 <= REACT_MAX_MS * NS_PER_MS; j++) {
                if (dir * trail[j] >= REACT_SPEED) {
                    k = j;
                    break;
                }
            }
            if (k < 0) {
                out.noResponse++;
                continue;
            }
            int m = k;
            while (m > i && dir * (hy[m] - hy[m - 1]) <= 0) {
                m--;
            }
            if (dir * (hy[m] - hy[m - 1]) <= 0) {
                out.noResponse++;
                continue;
            }
            int onset = m;
            for (int j = m - 1; j > seg[i]; j--) {
                double d = dir * (hy[j] - hy[j - 1]);
                if (d < 0) {
                    break;
                }
                if (d > 0) {
                    onset = j;
                } else if (t[onset] - t[j] > STILL_MS * NS_PER_MS) {
                    break;
                }
            }
            if (onset < i) {
                out.anticipated++;
            } else {
                out.reactionMs.add((t[onset] - t0) / NS_PER_MS);
            }
        }
    }

    /** Flicks, and the overshoot of those toward the target (see the FLICK_, TOWARD_, OVER_ and BACK_ constants). */
    private static void flicks(Recording r, Report out, double[] hy, double[] hp, double[] speed,
                               int[] seg, int[] segEnd, int[] tseg, int[] tsegEnd) {
        long[] t = r.t;
        int i = 0;
        while (i < r.n) {
            if (speed[i] <= FLICK_FROM || r.gui[i]) {
                i++;
                continue;
            }
            int start = i;
            int end = i;
            int peak = i;
            while (end + 1 <= segEnd[i] && speed[end + 1] > FLICK_FROM) {
                end++;
                if (speed[end] > speed[peak]) {
                    peak = end;
                }
            }
            i = end + 1;
            if (speed[peak] < FLICK_PEAK) {
                continue;
            }
            // The centered window starts and ends half a window early and late: trim the frames that did not move.
            int a = start;
            while (a < peak && !moved(hy, hp, seg, a)) {
                a++;
            }
            int b = end;
            while (b > peak && !moved(hy, hp, seg, b)) {
                b--;
            }
            int from = a > seg[a] ? a - 1 : a;
            double ms = (t[b] - t[from]) / NS_PER_MS;
            double shape = ms > 0 ? Math.max(0, Math.min(1, (t[peak] - t[from]) / NS_PER_MS / ms)) : Double.NaN;
            double my = hy[b] - hy[from];
            double mp = hp[b] - hp[from];
            double amplitude = Math.hypot(my, mp);

            boolean toward = false;
            double ey = 0;
            double ep = 0;
            if (r.tid[from] != 0 && tseg[b] == tseg[from]) {
                ey = r.tyc[from];
                ep = r.tpc[from];
                double e = Math.hypot(ey, ep);
                toward = e > 0 && amplitude > 0 && (my * ey + mp * ep) / (e * amplitude) >= TOWARD_COS;
            }
            out.flicks.add(new Flick(speed[peak], ms, shape, amplitude, toward));
            if (!toward) {
                continue;
            }
            out.toward++;
            double e = Math.hypot(ey, ep);
            double uy = ey / e;
            double up = ep / e;
            double over = 0;
            int exit = -1;
            int lastFrame = tsegEnd[from];
            for (int j = from; j <= lastFrame && t[j] - t[b] <= OVER_AFTER_MS * NS_PER_MS; j++) {
                double past = -(r.tye[j] * uy + r.tpe[j] * up);
                if (past > 1e-9) {
                    if (exit < 0) {
                        exit = j;
                    }
                    over = Math.max(over, past);
                }
            }
            if (exit < 0) {
                continue;
            }
            out.overshootDeg.add(over);
            int back = -1;
            for (int j = exit + 1; j <= lastFrame && t[j] - t[exit] <= BACK_MAX_MS * NS_PER_MS; j++) {
                if (r.tye[j] == 0 && r.tpe[j] == 0) {
                    back = j;
                    break;
                }
            }
            if (back < 0) {
                out.noBack++;
            } else {
                out.backMs.add((t[back] - t[exit]) / NS_PER_MS);
            }
        }
    }

    private static boolean moved(double[] hy, double[] hp, int[] seg, int j) {
        return j > seg[j] && (hy[j] != hy[j - 1] || hp[j] != hp[j - 1]);
    }

    /** Center error while the target strafes (see STRAFE_SPEED). */
    private static void tracking(Recording r, Report out, double[] lat, int[] tseg) {
        double[] err = new double[r.n];
        int count = 0;
        long ns = 0;
        for (int j = 0; j < r.n; j++) {
            if (r.gui[j] || Double.isNaN(lat[j]) || Math.abs(lat[j]) < STRAFE_SPEED) {
                continue;
            }
            err[count++] = Math.hypot(r.tyc[j], r.tpc[j]);
            if (r.tye[j] == 0 && r.tpe[j] == 0) {
                out.trackOnBox++;
            }
            if (j > tseg[j]) {
                ns += r.t[j] - r.t[j - 1];
            }
        }
        out.trackError = Arrays.copyOf(err, count);
        Arrays.sort(out.trackError);
        out.trackSeconds = ns / 1e9;
    }

    /** Presses of the attack key, and what the attacks did. */
    private static void clicks(Recording r, Report out) {
        List<Long> downs = new ArrayList<>();
        long pending = -1;
        for (Event e : r.events) {
            switch (e.what()) {
                case "atk_down" -> {
                    downs.add(e.t());
                    pending = e.t();
                }
                case "atk_up" -> {
                    if (pending >= 0) {
                        out.holdMs.add((e.t() - pending) / NS_PER_MS);
                        pending = -1;
                    }
                }
                case "hit" -> {
                    out.hits++;
                    if ("p".equals(e.kind())) {
                        out.hitsPlayer++;
                    }
                    try {
                        if (Double.parseDouble(e.arg()) >= FULL_CHARGE) {
                            out.fullCharge++;
                        }
                    } catch (NumberFormatException ignored) {
                        // no charge written: not counted as full
                    }
                }
                case "stab" -> out.stabs++;
                case "miss" -> out.misses.merge(e.arg().isEmpty() ? "?" : e.arg(), 1, Integer::sum);
                default -> {
                }
            }
        }
        out.presses = downs.size();
        int a = 0;
        for (int i = 0; i < downs.size(); i++) {
            if (i > 0) {
                double ms = (downs.get(i) - downs.get(i - 1)) / NS_PER_MS;
                if (ms < CLICK_GAP_MS) {
                    out.intervalMs.add(ms);
                }
            }
            while (downs.get(i) - downs.get(a) >= 1000 * MS_NS) {
                a++;
            }
            out.maxPerSecond = Math.max(out.maxPerSecond, i - a + 1);
        }
    }

    /** Jitter while resting on the target (see the REST_, JITTER_ and SMALL_ constants). */
    private static void jitter(Recording r, Report out, double[] hy, double[] hp, double[] speed, int[] tsegEnd) {
        long[] t = r.t;
        double half = JITTER_WINDOW_MS / 2 * NS_PER_MS;
        double sum = 0;
        long count = 0;
        long small = 0;
        long ns = 0;
        int i = 0;
        while (i < r.n) {
            if (!rest(r, speed, i)) {
                i++;
                continue;
            }
            int a = i;
            int b = i;
            while (b + 1 <= tsegEnd[i] && rest(r, speed, b + 1)) {
                b++;
            }
            i = b + 1;
            if (t[b] - t[a] < REST_MIN_MS * NS_PER_MS) {
                continue;
            }
            ns += t[b] - t[a];
            int len = b - a + 1;
            double[] sy = new double[len + 1];
            double[] sp = new double[len + 1];
            for (int q = 0; q < len; q++) {
                sy[q + 1] = sy[q] + hy[a + q];
                sp[q + 1] = sp[q] + hp[a + q];
            }
            int lo = a;
            int hi = a;
            for (int q = a; q <= b; q++) {
                while (t[lo] < t[q] - half) {
                    lo++;
                }
                while (hi + 1 <= b && t[hi + 1] <= t[q] + half) {
                    hi++;
                }
                int w = hi - lo + 1;
                double my = (sy[hi - a + 1] - sy[lo - a]) / w;
                double mp = (sp[hi - a + 1] - sp[lo - a]) / w;
                sum += (hy[q] - my) * (hy[q] - my) + (hp[q] - mp) * (hp[q] - mp);
                count++;
                if (q > a) {
                    double step = Math.hypot(hy[q] - hy[q - 1], hp[q] - hp[q - 1]);
                    if (step > 0 && step < SMALL_STEP) {
                        small++;
                    }
                }
            }
        }
        out.restSeconds = ns / 1e9;
        if (count > 0) {
            out.jitterRms = Math.sqrt(sum / count);
            out.smallPerSecond = ns > 0 ? small / (ns / 1e9) : Double.NaN;
        }
    }

    private static boolean rest(Recording r, double[] speed, int j) {
        return !r.gui[j] && r.tid[j] != 0 && r.tye[j] == 0 && r.tpe[j] == 0 && speed[j] < REST_SPEED;
    }

    /** For each frame, the last frame of its piece ({@code from[i]} is the first). */
    private static int[] ends(int[] from) {
        int n = from.length;
        int[] to = new int[n];
        to[n - 1] = n - 1;
        for (int i = n - 2; i >= 0; i--) {
            to[i] = from[i + 1] == from[i] ? to[i + 1] : i;
        }
        return to;
    }

    /** Rate of x per second over [t - half, t + half], inside the frame's piece; 0 when the piece has one frame. */
    static void centered(long[] t, double[] x, int[] from, int[] to, double half, double[] out) {
        int n = out.length;
        int a = 0;
        int b = 0;
        for (int i = 0; i < n; i++) {
            while (t[a] < t[i] - half) {
                a++;
            }
            if (b < i) {
                b = i;
            }
            while (b + 1 < n && t[b + 1] <= t[i] + half) {
                b++;
            }
            int lo = Math.max(a, from[i]);
            int hi = Math.min(b, to[i]);
            if (hi == lo) {
                lo = Math.max(from[i], i - 1);
                hi = Math.min(to[i], i + 1);
            }
            out[i] = hi > lo && t[hi] > t[lo] ? (x[hi] - x[lo]) / ((t[hi] - t[lo]) / 1e9) : 0;
        }
    }

    /** Rate of x per second over (t - window, t], inside the frame's piece. */
    static void trailing(long[] t, double[] x, int[] from, double window, double[] out) {
        int a = 0;
        for (int i = 0; i < out.length; i++) {
            while (t[a] < t[i] - window) {
                a++;
            }
            int lo = Math.max(a, from[i]);
            out[i] = i > lo && t[i] > t[lo] ? (x[i] - x[lo]) / ((t[i] - t[lo]) / 1e9) : 0;
        }
    }

    static double[] sorted(List<Double> values) {
        double[] a = new double[values.size()];
        for (int i = 0; i < a.length; i++) {
            a[i] = values.get(i);
        }
        Arrays.sort(a);
        return a;
    }

    /** Percentile with linear interpolation; NaN when there is nothing. */
    static double pct(double[] sorted, double p) {
        if (sorted.length == 0) {
            return Double.NaN;
        }
        double x = p * (sorted.length - 1);
        int lo = (int) Math.floor(x);
        int hi = Math.min(sorted.length - 1, lo + 1);
        return sorted[lo] + (sorted[hi] - sorted[lo]) * (x - lo);
    }

    // ------------------------------------------------------------------ output

    static void print(Report r) {
        Recording rec = r.rec;
        line("=== %s (%s) ===", rec.name, rec.mode);
        if (rec.n == 0) {
            line("no frames%s", rec.truncated ? " (file truncated)" : "");
            return;
        }
        line("duration %.1f s, %d frames, %.0f fps mean, sensitivity %s%s, raw input %s",
                r.seconds, rec.n, rec.fpsSum / rec.n, num(rec.sens, 3), rec.sensChanged ? " (changed during the file)" : "",
                rec.rawFrames * 2 > rec.n ? "yes" : "no");
        line("quality: %d rotations without mouse out of %d frames with rotation%s%s", r.foreign, r.turned,
                rec.badLines > 0 ? ", " + rec.badLines + " unreadable lines" : "",
                rec.truncated ? ", file truncated (read as far as it goes)" : "");

        double[] re = sorted(r.reactionMs);
        line("reaction: %d reversals of the aimed target, %d measured, median %s ms (p10 %s, p25 %s, p75 %s, p90 %s);"
                        + " anticipated %d, no response within %.0f ms %d",
                r.reversals, re.length, num(pct(re, 0.5), 0), num(pct(re, 0.1), 0), num(pct(re, 0.25), 0),
                num(pct(re, 0.75), 0), num(pct(re, 0.9), 0), r.anticipated, REACT_MAX_MS, r.noResponse);
        if (re.length > 0) {
            line("  distribution (50 ms): %s", histogram(re, 50));
        }

        double[] peak = new double[r.flicks.size()];
        double[] ms = new double[peak.length];
        double[] shape = new double[peak.length];
        double[] amp = new double[peak.length];
        for (int i = 0; i < peak.length; i++) {
            Flick f = r.flicks.get(i);
            peak[i] = f.peak();
            ms[i] = f.ms();
            shape[i] = f.shape();
            amp[i] = f.amplitude();
        }
        Arrays.sort(peak);
        Arrays.sort(ms);
        Arrays.sort(shape);
        Arrays.sort(amp);
        line("flick: %d (%d toward the target), peak median %s deg/s (p90 %s), duration median %s ms, shape median %s"
                        + " (peak / duration), amplitude median %s deg",
                peak.length, r.toward, num(pct(peak, 0.5), 0), num(pct(peak, 0.9), 0), num(pct(ms, 0.5), 0),
                num(pct(shape, 0.5), 2), num(pct(amp, 0.5), 1));

        double[] ov = sorted(r.overshootDeg);
        double[] back = sorted(r.backMs);
        line("overshoot: %d of %d flicks toward the target past the box (%s %%), median %s deg (p90 %s),"
                        + " back inside median %s ms (p90 %s), %d never back inside",
                ov.length, r.toward, num(r.toward > 0 ? 100.0 * ov.length / r.toward : Double.NaN, 0),
                num(pct(ov, 0.5), 2), num(pct(ov, 0.9), 2), num(pct(back, 0.5), 0), num(pct(back, 0.9), 0), r.noBack);

        double[] te = r.trackError;
        double mean = 0;
        for (double v : te) {
            mean += v;
        }
        mean = te.length > 0 ? mean / te.length : Double.NaN;
        line("tracking: %.1f s with the target strafing, error from the center mean %s deg (p50 %s, p90 %s, p99 %s),"
                        + " on the box %s %%",
                r.trackSeconds, num(mean, 2), num(pct(te, 0.5), 2), num(pct(te, 0.9), 2), num(pct(te, 0.99), 2),
                num(te.length > 0 ? 100.0 * r.trackOnBox / te.length : Double.NaN, 1));

        double[] iv = sorted(r.intervalMs);
        double[] hold = sorted(r.holdMs);
        line("click: %d presses, interval median %s ms (p10 %s, p90 %s), %s CPS, max %d in 1 s, held median %s ms",
                r.presses, num(pct(iv, 0.5), 0), num(pct(iv, 0.1), 0), num(pct(iv, 0.9), 0), num(r.cps(), 1),
                r.maxPerSecond, num(pct(hold, 0.5), 0));
        line("hits: %d (players %d, mobs %d), full charge %d (%s %%), empty swings %d %s, stabs %d",
                r.hits, r.hitsPlayer, r.hits - r.hitsPlayer, r.fullCharge,
                num(r.hits > 0 ? 100.0 * r.fullCharge / r.hits : Double.NaN, 0), r.missCount(), r.misses, r.stabs);
        line("jitter: %.1f s resting on the target, RMS %s deg, %s small movements per second",
                r.restSeconds, num(r.jitterRms, 3), num(r.smallPerSecond, 1));
    }

    private static String histogram(double[] sorted, int bucket) {
        Map<Integer, Integer> counts = new TreeMap<>();
        for (double v : sorted) {
            counts.merge((int) Math.floor(v / bucket), 1, Integer::sum);
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Integer, Integer> e : counts.entrySet()) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(e.getKey() * bucket).append('-').append((e.getKey() + 1) * bucket).append(": ").append(e.getValue());
        }
        return sb.toString();
    }

    private static String num(double v, int decimals) {
        return Double.isNaN(v) ? "-" : String.format(Locale.ROOT, "%." + decimals + "f", v);
    }

    private static void line(String format, Object... args) {
        System.out.println(String.format(Locale.ROOT, format, args));
    }

    // ------------------------------------------------------------------ synthetic file

    /** The columns the mod writes (format 1), for the synthetic file. */
    static final String SAMPLE_HEADER = "k,t,tick,pt,fps,gui,dx,dy,sens,invx,invy,raw,cine,yaw,pitch,"
            + "fw,bk,lf,rt,jp,sp,sn,at,us,px,py,pz,eh,vx,vy,vz,gnd,item,chg,"
            + "tid,tk,tx,ty,tz,tw,th,td,tyc,tpc,tye,tpe,tin,thu,"
            + "ev,eid,ek,arg";

    /** What the synthetic file holds by construction; Units checks the reader against it. */
    record Sample(double reactionMs, double overshootDeg, double backMs, double flickMs, int presses, double cps,
                  int fullCharge, int misses) {
    }

    /**
     * Writes a synthetic recording at 200 FPS with a known reaction and a known overshoot.
     *
     * <p>Part 1: target 1, 4 blocks away, crosses the view at 40 deg/s and reverses at 500 ms. The hand tracks it
     * exactly, keeps turning the old way, and the first frame that turns the new way is 180 ms after the reversal
     * (then 80 deg/s until it is on the target again). Reaction: 180 ms.
     *
     * <p>Part 2, after a 200 ms pause: target 2 stands still at yaw 30, its box 2 degrees wide on each side of the
     * center. The hand rests at yaw 10, flicks 24 degrees in 120 ms (triangular speed, peak about 370 deg/s) to
     * yaw 34, 2 degrees past the box edge, waits 100 ms and comes back at 100 deg/s. Overshoot: 2 degrees; it leaves
     * the box at the 20th flick frame and is back inside 140 ms later. Then it rests on the box with a 0.05 degree
     * tremor while the attack key is pressed 5 times, 100 ms apart: 3 full-charge hits and 2 swings at the air.
     */
    static Sample writeSample(Path file) throws IOException {
        String[] cols = SAMPLE_HEADER.split(",");
        Map<String, Integer> at = new HashMap<>();
        for (int i = 0; i < cols.length; i++) {
            at.put(cols[i], i);
        }
        long frame = 5 * MS_NS;
        try (Writer w = new BufferedWriter(new OutputStreamWriter(
                new GZIPOutputStream(Files.newOutputStream(file)), StandardCharsets.UTF_8))) {
            Synth s = new Synth(w, cols, at);
            w.write("# prisma-aim format=1 mc=1.21.11 mode=singleplayer\n");
            w.write(SAMPLE_HEADER + "\n");

            // Part 1.
            long reversal = 500 * MS_NS;
            long react = 180 * MS_NS;
            double yaw = 20;
            double prev = yaw;
            for (long t = 0; t <= 1300 * MS_NS; t += frame) {
                double sec = t / 1e9;
                double need = t <= reversal ? 20 - 40 * sec : 40 * (sec - 0.5);
                if (t <= reversal) {
                    yaw = need;
                } else if (t < reversal + react) {
                    yaw -= 0.2;
                } else {
                    yaw = Math.min(yaw + 0.4, need);
                }
                s.frame(t, yaw, 5, yaw - prev, 1, need, 5, 4.0, 4.29, 12.0);
                prev = yaw;
            }

            // Part 2.
            List<Double> steps = new ArrayList<>();
            for (int f = 0; f < 40; f++) {
                steps.add(0.0);
            }
            for (int k = 1; k <= 24; k++) {
                steps.add(24.0 * Math.min(k, 25 - k) / 156.0);
            }
            for (int f = 0; f < 20; f++) {
                steps.add(0.0);
            }
            for (int f = 0; f < 6; f++) {
                steps.add(-0.5);
            }
            for (int f = 0; f < 100; f++) {
                steps.add(f % 2 == 0 ? 0.05 : -0.05);
            }
            long base = 1500 * MS_NS;
            List<Object[]> events = new ArrayList<>();
            for (int q = 0; q < 5; q++) {
                long down = base + (472 + 100L * q) * MS_NS;
                events.add(new Object[] {down, "atk_down", "", "", ""});
                events.add(new Object[] {down + MS_NS, q < 3 ? "hit" : "miss", q < 3 ? "2" : "", q < 3 ? "p" : "",
                        q < 3 ? "1.000" : "air"});
                events.add(new Object[] {down + 40 * MS_NS, "atk_up", "", "", ""});
            }
            int next = 0;
            yaw = 10;
            for (int f = 0; f < steps.size(); f++) {
                long t = base + f * frame;
                while (next < events.size() && (long) events.get(next)[0] < t) {
                    Object[] e = events.get(next++);
                    s.event((long) e[0], (String) e[1], (String) e[2], (String) e[3], (String) e[4]);
                }
                double step = steps.get(f);
                yaw += step;
                s.frame(t, yaw, 5, step, 2, 30, 5, 3.0, 2.0, 10.0);
            }
        }
        return new Sample(180, 2.0, 140, 120, 5, 10.0, 3, 2);
    }

    /** Writes the rows of the synthetic file. */
    private static final class Synth {
        private final Writer w;
        private final String[] cols;
        private final Map<String, Integer> at;

        Synth(Writer w, String[] cols, Map<String, Integer> at) {
            this.w = w;
            this.cols = cols;
            this.at = at;
        }

        /** A frame: the player at the origin; the target {@code dist} blocks away in the direction {@code needYaw}. */
        void frame(long t, double yaw, double pitch, double step, int id, double needYaw, double needPitch,
                   double dist, double halfW, double halfH) throws IOException {
            String[] f = blank();
            double yc = needYaw - yaw;
            double pc = needPitch - pitch;
            double ye = yc > halfW ? yc - halfW : yc < -halfW ? yc + halfW : 0;
            double pe = pc > halfH ? pc - halfH : pc < -halfH ? pc + halfH : 0;
            set(f, "k", "f");
            set(f, "t", Long.toString(t));
            set(f, "tick", Long.toString(t / (50 * MS_NS)));
            set(f, "pt", "0");
            set(f, "fps", "200");
            set(f, "gui", "0");
            set(f, "dx", d(step == 0 ? 0 : step / 0.15));
            set(f, "dy", "0");
            set(f, "sens", "0.500000");
            set(f, "invx", "0");
            set(f, "invy", "0");
            set(f, "raw", "1");
            set(f, "cine", "0");
            set(f, "yaw", d(yaw));
            set(f, "pitch", d(pitch));
            for (String key : new String[] {"fw", "bk", "lf", "rt", "jp", "sp", "sn", "at", "us", "gnd"}) {
                set(f, key, "0");
            }
            set(f, "gnd", "1");
            for (String key : new String[] {"px", "py", "pz", "vx", "vy", "vz"}) {
                set(f, key, "0");
            }
            set(f, "eh", "1.62");
            set(f, "item", "minecraft:diamond_sword");
            set(f, "chg", "1.000");
            set(f, "tid", Integer.toString(id));
            set(f, "tk", "p");
            set(f, "tx", d(-Math.sin(Math.toRadians(needYaw)) * dist));
            set(f, "ty", "0");
            set(f, "tz", d(Math.cos(Math.toRadians(needYaw)) * dist));
            set(f, "tw", "0.600");
            set(f, "th", "1.800");
            set(f, "td", d(dist));
            set(f, "tyc", d(yc));
            set(f, "tpc", d(pc));
            set(f, "tye", d(ye));
            set(f, "tpe", d(pe));
            set(f, "tin", ye == 0 && pe == 0 ? "1" : "0");
            set(f, "thu", "0");
            w.write(String.join(",", f));
            w.write('\n');
        }

        void event(long t, String what, String eid, String kind, String arg) throws IOException {
            String[] f = blank();
            set(f, "k", "e");
            set(f, "t", Long.toString(t));
            set(f, "tick", Long.toString(t / (50 * MS_NS)));
            set(f, "ev", what);
            set(f, "eid", eid);
            set(f, "ek", kind);
            set(f, "arg", arg);
            w.write(String.join(",", f));
            w.write('\n');
        }

        private String[] blank() {
            String[] f = new String[cols.length];
            Arrays.fill(f, "");
            return f;
        }

        private void set(String[] f, String key, String value) {
            f[at.get(key)] = value;
        }

        private static String d(double v) {
            return String.format(Locale.ROOT, "%.6f", v);
        }
    }

    // ------------------------------------------------------------------ main

    public static void main(String[] args) throws IOException {
        if (args.length == 0) {
            System.out.println("usage: bancoMira --args=\"<aim-*.csv.gz file or prisma-aim folder>\""
                    + "  or  --args=\"--esempio <file>\"");
            System.exit(2);
        }
        if ("--esempio".equals(args[0])) {
            Path file = Paths.get(args.length > 1 ? args[1] : "aim-esempio.csv.gz").toAbsolutePath();
            writeSample(file);
            System.out.println("sample file written: " + file);
            System.out.println();
            print(analyze(read(file)));
            return;
        }
        List<Path> files = new ArrayList<>();
        for (String arg : args) {
            Path p = Paths.get(arg);
            if (Files.isDirectory(p)) {
                try (Stream<Path> list = Files.list(p)) {
                    list.filter(f -> Files.isRegularFile(f)
                                    && (f.getFileName().toString().endsWith(".csv")
                                    || f.getFileName().toString().endsWith(".csv.gz")))
                            .sorted()
                            .forEach(files::add);
                }
            } else {
                files.add(p);
            }
        }
        if (files.isEmpty()) {
            System.out.println("no .csv or .csv.gz file in " + String.join(" ", args));
            System.exit(1);
        }
        int failed = 0;
        for (Path f : files) {
            try {
                print(analyze(read(f)));
            } catch (IOException e) {
                failed++;
                System.out.println("=== " + f.getFileName() + " ===");
                System.out.println("not readable: " + e.getMessage());
            }
            System.out.println();
        }
        if (failed == files.size()) {
            System.exit(1);
        }
    }
}
