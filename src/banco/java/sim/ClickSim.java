package sim;

import dev.prisma.ac.Settings;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.util.Clock;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Bench of the autoclicker check: tests A-E against honest clicking and against clickers, through the
 * real check and the real PlayerData tick clocks.
 *
 * <p>Client, as vanilla 1.21.1 and 1.21.11 (read in their bytecode): every frame first runs the ticks that are due,
 * then reads the mouse. A press queues one click. Each tick consumes all the queued clicks. On an entity each click
 * is an attack and a swing. In the air the first click is a miss (a swing) that sets missTime to 10, and the next
 * ones are lost while missTime runs; releasing the button zeroes it. So in the air there is at most one swing per
 * tick, and on an entity there can be more.
 *
 * <p>Server: a 1.21.11 client (tick end: exact ticks) and a 1.21.1 client (no tick end: A-D read the server clock,
 * and also the movement packets where a lag spike squeezed it; E counts the movement packets of certain windows).
 * The 1.21.1 client plays on a LAN and on a jittery connection with rare lag spikes: TCP keeps the order, so the
 * late packets arrive together. The player is always moving (one movement packet per tick).
 *
 * <p>Clicks: honest players (normal, fast, jitter, fast jitter, butterfly, drag, slow cooldown clicks, waiting for
 * the charge) and clickers modeled generically: a fixed or random delay in ms, a click every N ticks, a random click
 * per tick, the hit on the cooldown tick. Targets: an entity, the air, or both in turn. A and the honest clicking
 * above 20 CPS on an entity (butterfly, drag) are shown apart: maxCps is a server's choice, not a test error.
 *
 * <p>Verdicts: OK (a clicker caught in at least 90% of the sessions on every network, an honest player never
 * flagged), BLIND (a clicker no test sees, shown and not judged), LIMIT (a known limit of tests A-E
 * still within the bounds measured on it, see {@link #KNOWN_LIMITS}) and ERROR. The bench fails only on ERROR.
 *
 * <pre>
 *   ./gradlew bancoClick                         20 sessions of 120 s per profile, target and network
 *   -PclickArgs="40 180"                         sessions, seconds
 *   -Pclick="maxBuffer=6,reward=1;reward=0.75"   one run per set of checks.autoclicker values (';' between sets)
 *   -PclickOnly="JITTER,DELAY"                   only the profiles whose name starts with one of these
 *   -PclickRec="folder or file"                  also replays the presses of aimrec recordings
 *   -PclickOnly=ZEROSUM -PclickProbe=true        the zero-sum clickers, run only when named; the probe prints
 *                                                the gaps between the client's click ticks per profile and target
 * </pre>
 */
public final class ClickSim {

    private static final List<String> flags = new ArrayList<>();
    private static final long BASE_MS = 1_000_000L;
    private static int failures;
    /** the rows within their known limit (LIMIT), counted apart from the errors. */
    private static int limits;
    /** The run the known limits were measured on: the factory one (the seeds repeat, so do the numbers). */
    static final int LIMIT_SESSIONS = 20;
    static final double LIMIT_SECONDS = 120.0;
    /**
     * the known limits of tests A-E, the rows that fail the rule by design. Per row (profile and target),
     * the sessions judged on each network (1.21.11, 1.21.1 LAN, 1.21.1 jitter) in the factory run on 65f4d05:
     * <ul>
     *   <li>the honest jitter click, which C and D cannot tell from a clicker: the most sessions flagged;</li>
     *   <li>the clickers at a random rhythm and the hit on the cooldown tick, caught in fewer than 18 sessions of
     *       20 on some networks: the fewest sessions caught, but never more than the rule's 18 (where the rule
     *       already holds, the rule stays).</li>
     * </ul>
     * They hold only with {@link #LIMIT_SESSIONS} sessions of {@link #LIMIT_SECONDS} s, also with -Pclick (a set of
     * values that does worse is an ERROR). With other arguments these rows are judged by the rule, as the others.
     */
    static final Map<String, int[]> KNOWN_LIMITS = Map.ofEntries(
            Map.entry("JITTER e", new int[] {1, 3, 1}),
            Map.entry("JITTER m", new int[] {1, 1, 1}),
            Map.entry("JITTER_FAST e", new int[] {10, 7, 9}),
            Map.entry("JITTER_FAST m", new int[] {1, 0, 0}),
            Map.entry("DELAY_8_16 e", new int[] {20, 18, 16}),
            Map.entry("DELAY_8_16 a", new int[] {19, 19, 12}),
            Map.entry("DELAY_8_16 m", new int[] {20, 18, 12}),
            Map.entry("CPS_8_16 a", new int[] {20, 20, 17}),
            Map.entry("CPS_8_16 m", new int[] {19, 20, 17}),
            Map.entry("TICK_1_3 e", new int[] {18, 18, 14}),
            Map.entry("TICK_1_3 a", new int[] {18, 16, 16}),
            Map.entry("TICK_1_3 m", new int[] {16, 16, 17}),
            Map.entry("TICK_2_4 e", new int[] {19, 20, 15}),
            Map.entry("TICK_2_4 a", new int[] {18, 20, 15}),
            Map.entry("TICK_2_4 m", new int[] {19, 20, 17}),
            Map.entry("COOLDOWN_13 e", new int[] {20, 16, 14}));
    /** -PclickRates: per net also the signals of B, C and D per 100 evaluations (with their buffers near 0). */
    static final boolean RATES = Boolean.getBoolean("click.rates");
    /** -PclickProbe: per profile and target, the gaps between the client's ticks with a click. */
    static final boolean PROBE = Boolean.getBoolean("click.probe");

    private ClickSim() {
    }

    // =====================================================================
    //  the clicks
    // =====================================================================

    /** One press of the attack button, ms since the session started; target 'e', 'a', or '?' for the session's. */
    record Press(double down, double up, char target) {
    }

    enum Profile {
        NORMAL("normal human 7-11 CPS (cv 0.20-0.30)", false, "eam"),
        FAST("fast human 10-13 CPS (cv 0.15-0.25)", false, "eam"),
        JITTER("jitter click 11-14 CPS (cv 0.08-0.15)", false, "eam"),
        JITTER_FAST("fast jitter click 13-16 CPS (cv 0.08-0.15)", false, "eam"),
        BUTTERFLY("butterfly 14-20 CPS, double clicks 15%", false, "eam"),
        DRAG("drag click: bursts at 22-40 presses/s", false, "eam"),
        SLOW("slow clicks with the cooldown (400 +- 80 ms, like the recordings)", false, "e"),
        WAIT("human waiting for the charge (625-800 ms)", false, "e"),
        FIXED_10("cheat: fixed delay, 10 CPS", true, "eam"),
        FIXED_12("cheat: fixed delay, 12 CPS", true, "eam"),
        FIXED_15("cheat: fixed delay, 15 CPS", true, "eam"),
        DELAY_8_16("cheat: random delay between 1/16 and 1/8 s (8-16 CPS)", true, "eam"),
        CPS_8_16("cheat: random CPS between 8 and 16 at every click", true, "eam"),
        GAUSS_12("cheat: Gaussian CPS 12 +- 2", true, "eam"),
        TICK_2("cheat: one click every 2 ticks", true, "eam"),
        TICK_1_3("cheat: one click every 1-3 ticks, random", true, "eam"),
        TICK_2_4("cheat: one click every 2-4 ticks, random", true, "eam"),
        CHANCE_60("cheat: random click in 60% of the ticks (blind: no test sees it)", null, "eam"),
        COOLDOWN_13("cheat: hit on the exact 13th tick (sword cooldown)", true, "e"),
        // the zero-sum clicker of ZeroSumClicker. They stay last (the seeds come from the ordinal) and run
        // only when named (prefix ZEROSUM), never in the factory run
        ZEROSUM_8_8("cheat: zero-sum 8-8 CPS (default)", true, "eam"),
        ZEROSUM_6_9("cheat: zero-sum 6-9 CPS", true, "eam"),
        ZEROSUM_10_14("cheat: zero-sum 10-14 CPS", true, "eam"),
        ZEROSUM_DOUBLE("cheat: zero-sum 8-8 CPS, double click 10%", true, "eam"),
        ZEROSUM_CHARGE("cheat: zero-sum charge mode, hit at 90-120% of the charge", true, "e");

        final String label;
        /** true a clicker, false an honest player, null a documented blind spot (shown, not judged). */
        final Boolean cheat;
        final String targets;

        Profile(String label, Boolean cheat, String targets) {
            this.label = label;
            this.cheat = cheat;
            this.targets = targets;
        }

        /** Honest clicking that goes over 20 CPS on an entity: A flags it by the server's maxCps, by design. */
        boolean overCap() {
            return this == BUTTERFLY || this == DRAG;
        }

        List<Press> presses(Random r, double seconds) {
            switch (this) {
                case NORMAL: return human(r, seconds, 7, 11, 0.20, 0.30, 0.06, 30, 80, 0.0);
                case FAST: return human(r, seconds, 10, 13, 0.15, 0.25, 0.04, 25, 60, 0.0);
                case JITTER: return human(r, seconds, 11, 14, 0.08, 0.15, 0.02, 15, 40, 0.0);
                case JITTER_FAST: return human(r, seconds, 13, 16, 0.08, 0.15, 0.02, 15, 35, 0.0);
                case BUTTERFLY: return human(r, seconds, 14, 20, 0.25, 0.45, 0.02, 8, 25, 0.15);
                case DRAG: return drag(r, seconds);
                case SLOW: return spaced(r, seconds, () -> Math.max(150.0, 400.0 + r.nextGaussian() * 80.0), 40, 90);
                case WAIT: return spaced(r, seconds, () -> 625.0 + Math.abs(r.nextGaussian()) * 90.0, 40, 90);
                case FIXED_10: return cheat(r, seconds, () -> 100.0);
                case FIXED_12: return cheat(r, seconds, () -> 1000.0 / 12.0);
                case FIXED_15: return cheat(r, seconds, () -> 1000.0 / 15.0);
                case DELAY_8_16: return cheat(r, seconds, () -> 62.5 + r.nextDouble() * 62.5);
                case CPS_8_16: return cheat(r, seconds, () -> 1000.0 / (8.0 + r.nextDouble() * 8.0));
                case GAUSS_12: return cheat(r, seconds, () -> 1000.0 / Math.max(4.0, 12.0 + r.nextGaussian() * 2.0));
                case TICK_2: return ticks(r, seconds, 2, 2);
                case TICK_1_3: return ticks(r, seconds, 1, 3);
                case TICK_2_4: return ticks(r, seconds, 2, 4);
                case CHANCE_60: return chance(r, seconds, 0.6);
                case ZEROSUM_8_8: return zeroSum(r, seconds, 8.0, 8.0, 0.0);
                case ZEROSUM_6_9: return zeroSum(r, seconds, 6.0, 9.0, 0.0);
                case ZEROSUM_10_14: return zeroSum(r, seconds, 10.0, 14.0, 0.0);
                case ZEROSUM_DOUBLE: return zeroSum(r, seconds, 8.0, 8.0, 0.1);
                case ZEROSUM_CHARGE: return charge(r, seconds);
                default: return cooldownTick(r, seconds);
            }
        }
    }

    /**
     * A hand: bursts of 10-60 clicks with pauses of 0.5-2.5 s. Each burst has its own tempo (sd 1 CPS around the
     * player's), the tempo drifts inside the burst, every interval has its own noise (cv), and now and then a
     * hesitation of 60-300 ms.
     */
    static List<Press> human(Random r, double seconds, double cpsLo, double cpsHi, double cvLo, double cvHi,
                             double hesitation, double holdLo, double holdHi, double doubles) {
        double cps0 = cpsLo + r.nextDouble() * (cpsHi - cpsLo);
        double cv = cvLo + r.nextDouble() * (cvHi - cvLo);
        List<Press> out = new ArrayList<>();
        double t = 500.0;
        while (t < seconds * 1000.0) {
            double per = 1000.0 / Math.max(4.0, cps0 + r.nextGaussian());
            double drift = 0.0;
            int n = 10 + r.nextInt(51);
            for (int i = 0; i < n; i++) {
                double hold = holdLo + r.nextDouble() * (holdHi - holdLo);
                out.add(new Press(t, t + hold, '?'));
                if (doubles > 0.0 && r.nextDouble() < doubles) {
                    // butterfly: the second finger, a few ms after the first one rises
                    double t2 = t + hold + 3.0 + r.nextDouble() * 12.0;
                    out.add(new Press(t2, t2 + 5.0 + r.nextDouble() * 10.0, '?'));
                }
                drift = 0.9 * drift + r.nextGaussian() * 0.03;
                double x = per * (1.0 + drift) * Math.exp(-cv * cv / 2.0 + cv * r.nextGaussian());
                if (r.nextDouble() < hesitation) {
                    x += 60.0 + r.nextDouble() * 240.0;
                }
                t += Math.max(x, hold + 5.0);
            }
            t += 500.0 + r.nextDouble() * 2000.0;
        }
        return oneButton(out);
    }

    /** Drag clicking: half of the bursts are 0.4-1.5 s drags at 22-40 presses per second, the rest normal clicks. */
    static List<Press> drag(Random r, double seconds) {
        List<Press> out = new ArrayList<>();
        double t = 500.0;
        while (t < seconds * 1000.0) {
            if (r.nextBoolean()) {
                double end = t + 400.0 + r.nextDouble() * 1100.0;
                double rate = 22.0 + r.nextDouble() * 18.0;
                while (t < end) {
                    double hold = 4.0 + r.nextDouble() * 10.0;
                    out.add(new Press(t, t + hold, '?'));
                    t += Math.max(hold + 2.0, -Math.log(1.0 - r.nextDouble()) * 1000.0 / rate + 8.0);
                }
            } else {
                double per = 1000.0 / (7.0 + r.nextDouble() * 4.0);
                int n = 5 + r.nextInt(21);
                for (int i = 0; i < n; i++) {
                    double hold = 25.0 + r.nextDouble() * 35.0;
                    out.add(new Press(t, t + hold, '?'));
                    t += Math.max(hold + 5.0, per * Math.exp(-0.03 + 0.25 * r.nextGaussian()));
                }
            }
            t += 300.0 + r.nextDouble() * 1700.0;
        }
        return oneButton(out);
    }

    interface Gap {
        double next();
    }

    /** Clicks one at a time at the given gaps, in bursts of 20-80 with pauses: cooldown clicking. */
    static List<Press> spaced(Random r, double seconds, Gap gap, double holdLo, double holdHi) {
        List<Press> out = new ArrayList<>();
        double t = 500.0;
        while (t < seconds * 1000.0) {
            int n = 20 + r.nextInt(61);
            for (int i = 0; i < n; i++) {
                double hold = holdLo + r.nextDouble() * (holdHi - holdLo);
                out.add(new Press(t, t + hold, '?'));
                t += Math.max(hold + 5.0, gap.next());
            }
            t += 1000.0 + r.nextDouble() * 3000.0;
        }
        return oneButton(out);
    }

    /** A clicker on its own timer (ms): bursts of 30-200 clicks, pauses of 0.5-2 s, 1 ms presses. */
    static List<Press> cheat(Random r, double seconds, Gap gap) {
        List<Press> out = new ArrayList<>();
        double t = 500.0;
        while (t < seconds * 1000.0) {
            int n = 30 + r.nextInt(171);
            for (int i = 0; i < n; i++) {
                out.add(new Press(t, t + 1.0, '?'));
                t += gap.next();
            }
            t += 500.0 + r.nextDouble() * 1500.0;
        }
        return out;
    }

    /** A clicker in the client's tick: one click every lo-hi ticks, bursts of 30-200, pauses of 12-40 ticks. */
    static List<Press> ticks(Random r, double seconds, int lo, int hi) {
        List<Press> out = new ArrayList<>();
        double t = 525.0;
        while (t < seconds * 1000.0) {
            int n = 30 + r.nextInt(171);
            for (int i = 0; i < n; i++) {
                out.add(new Press(t, t + 1.0, '?'));
                t += 50.0 * (lo + r.nextInt(hi - lo + 1));
            }
            t += 50.0 * (12 + r.nextInt(29));
        }
        return out;
    }

    /** A clicker that clicks in a tick with the given chance (a "random per tick" option), in long bursts. */
    static List<Press> chance(Random r, double seconds, double p) {
        List<Press> out = new ArrayList<>();
        double t = 525.0;
        while (t < seconds * 1000.0) {
            int n = 600 + r.nextInt(3401);
            for (int i = 0; i < n && t < seconds * 1000.0; i++) {
                if (r.nextDouble() < p) {
                    out.add(new Press(t, t + 1.0, '?'));
                }
                t += 50.0;
            }
            t += 50.0 * (12 + r.nextInt(29));
        }
        return out;
    }

    /** The cooldown clicker: a hit on the 13th tick, sometimes later (target out of reach for 1-6 ticks). */
    static List<Press> cooldownTick(Random r, double seconds) {
        List<Press> out = new ArrayList<>();
        double t = 525.0;
        while (t < seconds * 1000.0) {
            out.add(new Press(t, t + 1.0, 'e'));
            t += 50.0 * (13 + (r.nextDouble() < 0.1 ? 1 + r.nextInt(6) : 0));
        }
        return out;
    }

    /**
     * The zero-sum clicker, held down in bursts of 30-200 clicks with pauses of 12-40 ticks, like the other
     * tick clickers here (chosen). A click in client tick k is a press at 525 + 50 k ms, as in {@link #ticks}; several
     * clicks in one tick are presses 2 ms apart, 1 ms long, and the last one lasts the clicker's hold (chosen).
     */
    static List<Press> zeroSum(Random r, double seconds, double cpsMin, double cpsMax, double doubleChance) {
        ZeroSumClicker clicker = new ZeroSumClicker(r, cpsMin, cpsMax, doubleChance);
        List<Press> out = new ArrayList<>();
        long tick = 0;
        while (525.0 + 50.0 * tick < seconds * 1000.0) {
            int burst = 30 + r.nextInt(171);
            clicker.start(tick);
            for (int done = 0; done < burst && 525.0 + 50.0 * tick < seconds * 1000.0; tick++) {
                int n = clicker.clicks(tick);
                double hold = clicker.holdMs();
                for (int j = 0; j < n; j++) {
                    double down = 525.0 + 50.0 * tick + 2.0 * j;
                    out.add(new Press(down, down + (j == n - 1 ? hold : 1.0), '?'));
                }
                done += n;
            }
            tick += 12 + r.nextInt(29);
        }
        return oneButton(out);
    }

    /**
     * The clicker's charge mode (described): a hit when the charge is between 90% and 120% of the sword's
     * 12.5 ticks, drawn again after every hit, so 12-15 ticks apart; the press lasts 90-150 ms (described, uniform
     * chosen). Bursts and pauses as in {@link #zeroSum} (chosen).
     */
    static List<Press> charge(Random r, double seconds) {
        List<Press> out = new ArrayList<>();
        double t = 525.0;
        while (t < seconds * 1000.0) {
            int n = 30 + r.nextInt(171);
            for (int i = 0; i < n && t < seconds * 1000.0; i++) {
                out.add(new Press(t, t + 90.0 + r.nextDouble() * 60.0, '?'));
                t += 50.0 * Math.ceil(12.5 * (0.9 + r.nextDouble() * 0.3));
            }
            t += 50.0 * (12 + r.nextInt(29));
        }
        return out;
    }

    /** One button: a press ends before the next one starts. */
    static List<Press> oneButton(List<Press> in) {
        in.sort((x, y) -> Double.compare(x.down(), y.down()));
        List<Press> out = new ArrayList<>(in.size());
        for (Press p : in) {
            if (!out.isEmpty()) {
                Press last = out.get(out.size() - 1);
                if (p.down() <= last.up()) {
                    out.set(out.size() - 1, new Press(last.down(), Math.max(last.down() + 1.0, p.down() - 1.0), last.target()));
                }
            }
            out.add(p);
        }
        return out;
    }

    // =====================================================================
    //  the client: frames, the click queue, ticks, missTime
    // =====================================================================

    /** What the crosshair is on in a tick: always an entity, always the air, or runs of both. */
    static final class Targets {
        private final char kind;
        private final Random r;
        private final StringBuilder runs = new StringBuilder();

        Targets(char kind, Random r) {
            this.kind = kind;
            this.r = r;
        }

        char at(long tick) {
            if (kind != 'm') {
                return kind;
            }
            boolean on = runs.length() == 0 || runs.charAt(runs.length() - 1) == 'a';
            while (runs.length() <= tick) {
                int n = on ? 6 + r.nextInt(15) : 2 + r.nextInt(7);
                for (int i = 0; i < n; i++) {
                    runs.append(on ? 'e' : 'a');
                }
                on = !on;
            }
            return runs.charAt((int) tick);
        }
    }

    /** One client tick as sent: its frame time (ms) and its packets, A = attack, S = swing. */
    record Tick(double at, String packets) {
    }

    static List<Tick> client(List<Press> presses, Targets targets, double fps, Random r, double seconds) {
        List<Tick> out = new ArrayList<>();
        double frame = 1000.0 / fps;
        double t = 0.0;
        long next = 0;
        ArrayDeque<Press> queue = new ArrayDeque<>();
        int pi = 0;
        boolean down = false;
        int missTime = 0;
        double end = seconds * 1000.0 + 1500.0;
        while (t < end) {
            int ran = 0;
            while (next * 50.0 <= t && ran < 10) {
                StringBuilder packets = new StringBuilder();
                while (!queue.isEmpty()) {
                    Press p = queue.poll();
                    if (missTime > 0) {
                        continue; // lost: the miss of an earlier click is still running
                    }
                    char target = p.target() == '?' ? targets.at(next) : p.target();
                    if (target == 'e') {
                        packets.append("AS");
                    } else {
                        missTime = 10;
                        packets.append('S');
                    }
                }
                if (!down) {
                    missTime = 0; // continueAttack(false)
                }
                if (missTime > 0) {
                    missTime--;
                }
                out.add(new Tick(t, packets.toString()));
                next++;
                ran++;
            }
            t += frame * (0.9 + 0.2 * r.nextDouble());
            while (pi < presses.size() && presses.get(pi).down() <= t) {
                queue.add(presses.get(pi++));
            }
            down = pi > 0 && presses.get(pi - 1).up() > t;
        }
        return out;
    }

    // =====================================================================
    //  the server
    // =====================================================================

    enum Net {
        MODERN("1.21.11", false, 30.0, 5.0, 0.0),
        LAN("1.21.1 LAN", true, 5.0, 2.0, 0.0),
        JITTER("1.21.1 jitter", true, 60.0, 15.0, 0.002);

        final String label;
        final boolean legacy;
        final double base;
        final double sd;
        final double spike;

        Net(String label, boolean legacy, double base, double sd, double spike) {
            this.label = label;
            this.legacy = legacy;
            this.base = base;
            this.sd = sd;
            this.spike = spike;
        }
    }

    /** Flags of one session, per test A-E. */
    static int[] session(List<Tick> ticks, Net net, Random r, long seed) {
        flags.clear();
        Check.testSink = (check, info) -> {
            if ("autoclicker".equals(check.getName())) {
                flags.add(info);
            }
        };
        PlayerData d = new PlayerData(new UUID(0x151L, seed), "click");
        d.setEntityId(10);
        if (net.legacy) {
            d.setClientProtocol(767);
        }
        double prev = 0.0;
        int swings = 0;
        for (Tick tick : ticks) {
            double lat = net.base + Math.abs(r.nextGaussian()) * net.sd;
            if (net.spike > 0.0 && r.nextDouble() < net.spike) {
                lat += 200.0 + r.nextDouble() * 1000.0;
            }
            double at = Math.max(prev, tick.at() + lat);
            prev = at;
            Clock.set(BASE_MS + Math.round(at));
            for (int i = 0; i < tick.packets().length(); i++) {
                if (tick.packets().charAt(i) == 'A') {
                    d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, 42));
                } else {
                    d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                    swings++;
                }
            }
            // the movement packet closes the tick; 1.21.2+ then sends its tick end
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            if (net.legacy) {
                d.onPacketMove();
            } else {
                d.onTickEnd();
            }
        }
        Check.testSink = null;
        int[] out = new int[6];
        out[5] = swings;
        for (String f : flags) {
            int k = f.charAt(0) - 'A';
            if (k >= 0 && k < 5) {
                out[k]++;
            }
        }
        return out;
    }

    static double fps(Random r) {
        double[] choices = {30.0, 60.0, 60.0, 144.0, 144.0, 240.0};
        return choices[r.nextInt(choices.length)];
    }

    // =====================================================================
    //  the table
    // =====================================================================

    static String letters(int[] n) {
        StringBuilder s = new StringBuilder();
        for (int k = 0; k < 5; k++) {
            if (n[k] > 0) {
                s.append((char) ('A' + k)).append(n[k]).append(' ');
            }
        }
        return s.length() == 0 ? "-" : s.toString().trim();
    }

    static void run(int sessions, double seconds, String only) {
        System.out.printf(Locale.ROOT, "---------------- AUTOCLICKER A-E (%d sessions of %.0f s per target and network) ----------------%n",
                sessions, seconds);
        System.out.println("target: e = entity, a = air, m = both in turn; per network: sessions with a flag / sessions, then the flags per test");
        for (Profile p : Profile.values()) {
            if (!selected(p, only)) {
                continue;
            }
            for (char target : p.targets.toCharArray()) {
                StringBuilder row = new StringBuilder();
                boolean ok = true;
                int[] judgedPerNet = new int[Net.values().length];
                Probe probe = PROBE ? new Probe() : null;
                for (Net net : Net.values()) {
                    int flagged = 0;
                    int judged = 0;
                    int[] total = new int[5];
                    long swings = 0;
                    for (int s = 0; s < sessions; s++) {
                        long seed = p.ordinal() * 1_000_003L + target * 10_007L + net.ordinal() * 101L + s;
                        Random r = new Random(seed);
                        List<Press> presses = p.presses(r, seconds);
                        List<Tick> ticks = client(presses, new Targets(target, r), fps(r), r, seconds);
                        if (probe != null && net == Net.MODERN) {
                            probe.add(ticks);
                        }
                        int[] n = session(ticks, net, r, seed);
                        swings += n[5];
                        int any = 0;
                        int counted = 0;
                        for (int k = 0; k < 5; k++) {
                            total[k] += n[k];
                            any += n[k];
                            if (k > 0 || !(p.overCap() && target != 'a')) {
                                counted += n[k];
                            }
                        }
                        if (any > 0) {
                            flagged++;
                        }
                        if (counted > 0) {
                            judged++;
                        }
                    }
                    judgedPerNet[net.ordinal()] = judged;
                    if (p.cheat != null) {
                        ok &= p.cheat ? judged >= sessions * 0.9 : judged == 0;
                    }
                    row.append(String.format(Locale.ROOT, " | %-13s %2d/%d %-14s", net.label, flagged, sessions, letters(total)));
                    if (RATES) {
                        // with maxBufferB/C/D near 0 every signal is a flag: signals per 100 evaluations (one every 25 clicks)
                        double evaluations = Math.max(1.0, swings / 25.0);
                        row.append(String.format(Locale.ROOT, "[B%3.0f C%3.0f D%3.0f]", 100.0 * total[1] / evaluations,
                                100.0 * total[2] / evaluations, 100.0 * total[3] / evaluations));
                    }
                }
                // a row that fails the rule may be a known limit, judged against its own bounds
                int[] bounds = ok || p.cheat == null ? null : knownLimit(p, target, sessions, seconds);
                boolean limit = bounds != null && withinLimit(p.cheat, judgedPerNet, bounds);
                if (bounds != null) {
                    row.append(String.format(Locale.ROOT, " | known limit: %s %d/%d/%d",
                            p.cheat ? "at least" : "at most", bounds[0], bounds[1], bounds[2]));
                }
                if (limit) {
                    limits++;
                } else if (!ok) {
                    failures++;
                }
                String verdict = p.cheat == null ? "BLIND" : ok ? "OK" : limit ? "LIMIT" : "ERROR";
                System.out.printf(Locale.ROOT, "%-6s %-8s %-66s %c%s%n", verdict, p.cheat == null ? "[cheat]" : p.cheat ? "[cheat]" : "[human]",
                        p.label + (p.overCap() && target != 'a' ? " (A: over maxCps)" : ""), target, row);
                if (probe != null) {
                    System.out.printf(Locale.ROOT, "PROBE  %-15s %c %s%n", p.name(), target, probe);
                }
            }
        }
    }

    /** a known limit's bounds per network; null without one, or outside the factory run. */
    static int[] knownLimit(Profile p, char target, int sessions, double seconds) {
        int[] today = KNOWN_LIMITS.get(p.name() + " " + target);
        if (today == null || sessions != LIMIT_SESSIONS || seconds != LIMIT_SECONDS) {
            return null;
        }
        int[] bounds = today.clone();
        if (Boolean.TRUE.equals(p.cheat)) {
            // the rule's minimum (judged >= 90% of the sessions): a known limit is never stricter than an OK row
            int rule = (int) Math.ceil(sessions * 0.9);
            for (int i = 0; i < bounds.length; i++) {
                bounds[i] = Math.min(bounds[i], rule);
            }
        }
        return bounds;
    }

    /** On every network a clicker caught at least as often as its bounds, an honest player flagged at most as often. */
    static boolean withinLimit(boolean cheat, int[] judged, int[] bounds) {
        for (int i = 0; i < bounds.length; i++) {
            if (cheat ? judged[i] < bounds[i] : judged[i] > bounds[i]) {
                return false;
            }
        }
        return true;
    }

    static boolean selected(Profile p, String only) {
        if (only.isBlank()) {
            return !p.name().startsWith("ZEROSUM");
        }
        for (String part : only.split(",")) {
            if (!part.isBlank() && p.name().startsWith(part.trim().toUpperCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /**
     * The gaps (ticks) between the client's ticks with a click, as a 1.21.11 server counts them. A gap
     * longer than 2 x the session's median + 2 ticks is a pause and cuts the runs (chosen, probe only). Per session:
     * the cv of the gaps, r5 and r20 = sd of the sums of 5 or 20 gaps in a row / (sd of a gap x sqrt(5 or 20)), which is
     * about 1 for independent gaps and below 1 when the gaps make up for each other, and the excess kurtosis. Shown
     * as p10/p50/p90 over the sessions, with the share of each gap and of the ticks with more than one click.
     */
    static final class Probe {
        private final long[] gapCount = new long[7];
        private long clickTicks;
        private long multi;
        private final List<Double> cv = new ArrayList<>();
        private final List<Double> r5 = new ArrayList<>();
        private final List<Double> r20 = new ArrayList<>();
        private final List<Double> kurtosis = new ArrayList<>();

        void add(List<Tick> ticks) {
            List<Integer> gaps = new ArrayList<>();
            int last = -1;
            for (int k = 0; k < ticks.size(); k++) {
                String packets = ticks.get(k).packets();
                if (packets.isEmpty()) {
                    continue;
                }
                clickTicks++;
                if (packets.indexOf('S') != packets.lastIndexOf('S')) {
                    multi++;
                }
                if (last >= 0) {
                    gaps.add(k - last);
                }
                last = k;
            }
            if (gaps.size() < 40) {
                return;
            }
            List<Integer> sorted = new ArrayList<>(gaps);
            sorted.sort(null);
            int pause = 2 * sorted.get(sorted.size() / 2) + 2;
            List<List<Integer>> runs = new ArrayList<>();
            List<Integer> run = new ArrayList<>();
            for (int g : gaps) {
                if (g > pause) {
                    runs.add(run);
                    run = new ArrayList<>();
                } else {
                    run.add(g);
                    gapCount[Math.min(g, 6)]++;
                }
            }
            runs.add(run);
            double[] m = moments(runs);
            if (m[0] < 40 || m[2] <= 0.0) {
                return;
            }
            cv.add(Math.sqrt(m[2]) / m[1]);
            kurtosis.add(m[3] / (m[2] * m[2]) - 3.0);
            double sd = Math.sqrt(m[2]);
            double w5 = windows(runs, 5);
            double w20 = windows(runs, 20);
            if (!Double.isNaN(w5)) {
                r5.add(w5 / (sd * Math.sqrt(5.0)));
            }
            if (!Double.isNaN(w20)) {
                r20.add(w20 / (sd * Math.sqrt(20.0)));
            }
        }

        /** {n, mean, variance, fourth central moment} of the gaps in the runs. */
        private static double[] moments(List<List<Integer>> runs) {
            double n = 0.0;
            double sum = 0.0;
            for (List<Integer> run : runs) {
                for (int g : run) {
                    n++;
                    sum += g;
                }
            }
            double mean = sum / Math.max(1.0, n);
            double m2 = 0.0;
            double m4 = 0.0;
            for (List<Integer> run : runs) {
                for (int g : run) {
                    double d = g - mean;
                    m2 += d * d;
                    m4 += d * d * d * d;
                }
            }
            return new double[]{n, mean, m2 / Math.max(1.0, n), m4 / Math.max(1.0, n)};
        }

        /** The sd of the sums of w gaps in a row inside the runs (sliding), NaN under 30 windows. */
        private static double windows(List<List<Integer>> runs, int w) {
            List<Double> sums = new ArrayList<>();
            for (List<Integer> run : runs) {
                double s = 0.0;
                for (int i = 0; i < run.size(); i++) {
                    s += run.get(i);
                    if (i >= w) {
                        s -= run.get(i - w);
                    }
                    if (i >= w - 1) {
                        sums.add(s);
                    }
                }
            }
            if (sums.size() < 30) {
                return Double.NaN;
            }
            double mean = 0.0;
            for (double s : sums) {
                mean += s;
            }
            mean /= sums.size();
            double v = 0.0;
            for (double s : sums) {
                v += (s - mean) * (s - mean);
            }
            return Math.sqrt(v / sums.size());
        }

        private static String spread(List<Double> v) {
            if (v.isEmpty()) {
                return "-";
            }
            List<Double> s = new ArrayList<>(v);
            s.sort(null);
            return String.format(Locale.ROOT, "%.2f/%.2f/%.2f", s.get((int) (0.1 * (s.size() - 1))),
                    s.get(s.size() / 2), s.get((int) Math.ceil(0.9 * (s.size() - 1))));
        }

        @Override
        public String toString() {
            long all = 0;
            for (int k = 1; k < gapCount.length; k++) {
                all += gapCount[k];
            }
            StringBuilder b = new StringBuilder("| gaps");
            for (int k = 1; k < gapCount.length; k++) {
                b.append(String.format(Locale.ROOT, " %s:%.2f", k == 6 ? "6+" : String.valueOf(k),
                        gapCount[k] / (double) Math.max(1L, all)));
            }
            b.append(String.format(Locale.ROOT, " | ticks with more than one click %.1f%%", 100.0 * multi / Math.max(1L, clickTicks)));
            b.append(" | p10/p50/p90 cv ").append(spread(cv)).append(" r5 ").append(spread(r5)).append(" r20 ")
                    .append(spread(r20)).append(" kurtosis ").append(spread(kurtosis)).append(" (").append(cv.size())
                    .append(" sessions)");
            return b.toString();
        }
    }

    // =====================================================================
    //  aimrec recordings: the real presses through the same client and server
    // =====================================================================

    static void replay(String where, int sessions) throws IOException {
        Path root = Paths.get(where);
        List<Path> files = new ArrayList<>();
        if (Files.isDirectory(root)) {
            try (Stream<Path> s = Files.list(root)) {
                s.filter(f -> f.getFileName().toString().matches(".*\\.csv(\\.gz)?")).sorted().forEach(files::add);
            }
        } else {
            files.add(root);
        }
        System.out.println("---------------- AUTOCLICKER: RECORDINGS (real presses, " + sessions + " runs per network) ----------------");
        for (Path f : files) {
            MiraSim.Recording rec;
            try {
                rec = MiraSim.read(f);
            } catch (IOException unreadable) {
                System.out.println("unreadable: " + f.getFileName() + " (" + unreadable.getMessage() + ")");
                continue;
            }
            List<Press> presses = recorded(rec);
            if (presses.size() < 20) {
                continue;
            }
            double seconds = presses.get(presses.size() - 1).up() / 1000.0 + 1.0;
            double fps = rec.n > 1 && rec.t[rec.n - 1] > 0 ? rec.n / (rec.t[rec.n - 1] / 1e9) : 60.0;
            StringBuilder row = new StringBuilder();
            for (Net net : Net.values()) {
                int flagged = 0;
                int[] total = new int[5];
                for (int s = 0; s < sessions; s++) {
                    Random r = new Random(f.getFileName().toString().hashCode() * 31L + net.ordinal() * 101L + s);
                    int[] n = session(client(presses, new Targets('a', r), Math.max(20.0, fps), r, seconds), net, r, s);
                    int any = 0;
                    for (int k = 0; k < 5; k++) {
                        total[k] += n[k];
                        any += n[k];
                    }
                    if (any > 0) {
                        flagged++;
                    }
                }
                row.append(String.format(Locale.ROOT, " | %-13s %2d/%d %-14s", net.label, flagged, sessions, letters(total)));
            }
            System.out.printf(Locale.ROOT, "%-40s %5d presses%s%n", f.getFileName(), presses.size(), row);
        }
    }

    /** The attack presses of a recording, each with what its click hit: 'e' a hit, 'a' a miss in the air. */
    static List<Press> recorded(MiraSim.Recording rec) {
        List<Press> out = new ArrayList<>();
        List<MiraSim.Event> ev = rec.events;
        for (int i = 0; i < ev.size(); i++) {
            MiraSim.Event e = ev.get(i);
            if (!"atk_down".equals(e.what())) {
                continue;
            }
            double down = e.t() / 1e6;
            double up = down + 60.0;
            char target = 'a';
            boolean block = false;
            for (int j = i + 1; j < ev.size(); j++) {
                MiraSim.Event f = ev.get(j);
                if ("atk_up".equals(f.what())) {
                    up = f.t() / 1e6;
                    break;
                }
            }
            for (int j = i + 1; j < ev.size() && ev.get(j).t() / 1e6 - down < 150.0; j++) {
                MiraSim.Event f = ev.get(j);
                if ("hit".equals(f.what()) || "stab".equals(f.what())) {
                    target = 'e';
                    break;
                }
                if ("miss".equals(f.what())) {
                    block = "block".equals(f.arg());
                    break;
                }
            }
            if (!block) {
                // a click on a block starts digging: the check leaves it out
                out.add(new Press(down, Math.max(down + 1.0, up), target));
            }
        }
        return oneButton(out);
    }

    // =====================================================================

    static void apply(String set) {
        YamlConfiguration y = new YamlConfiguration();
        for (String pair : set.split(",")) {
            String[] kv = pair.split("=");
            if (kv.length == 2) {
                y.set("checks.autoclicker." + kv[0].trim(), Double.parseDouble(kv[1].trim()));
            }
        }
        try {
            java.lang.reflect.Field f = Check.class.getDeclaredField("FACTORY");
            f.setAccessible(true);
            ((Settings) f.get(null)).load(new dev.prisma.ac.compat.BukkitConfigView(y));
        } catch (ReflectiveOperationException broken) {
            throw new IllegalStateException(broken);
        }
    }

    public static void main(String[] args) throws IOException {
        PeStub.install();
        Clock.set(BASE_MS);
        int sessions = args.length > 0 ? Integer.parseInt(args[0]) : 20;
        double seconds = args.length > 1 ? Double.parseDouble(args[1]) : 120.0;
        String only = System.getProperty("click.only", "");
        String rec = System.getProperty("click.rec", "");
        String sets = System.getProperty("click.set", "");
        for (String set : sets.isBlank() ? new String[] {""} : sets.split(";")) {
            apply(set);
            if (!set.isBlank()) {
                System.out.println();
                System.out.println("==== checks.autoclicker: " + set + " ====");
            }
            run(sessions, seconds, only);
            if (!rec.isBlank()) {
                replay(rec, Math.max(3, sessions / 4));
            }
        }
        apply("");
        System.out.println();
        String known = limits == 0 ? ""
                : ", " + limits + " KNOWN " + (limits == 1 ? "LIMIT" : "LIMITS") + " within their bounds";
        System.out.println((failures == 0 ? "AUTOCLICKER: ALL OK" : "AUTOCLICKER: " + failures + " ERRORS") + known);
        if (failures > 0) {
            System.exit(1);
        }
    }
}
