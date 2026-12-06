package sim;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.TreeMap;

import dev.prisma.ac.check.world.AfkMacroDetector;
import dev.prisma.ac.data.SensitivityResolver;

/**
 * bench for anti-AFK macros (the repeated movements of a macro, not being AFK).
 *
 * Every session is simulated tick by tick: a vanilla-like body (ground and air drag, jump, sneak, walls), a mouse
 * on the sensitivity grid ({@code (float)(counts * m) * 0.15F}) or a mod that sets the rotation directly, and from
 * time to time a hit with knockback (a mob, another player). The detector is the check's own
 * ({@link AfkMacroDetector}, factory values) and sees only what the server sees on a 1.21.2+ client: position,
 * rotation, the keys of PLAYER_INPUT, sneak, hand actions (swing, dig, use, attack) and the hits it takes.
 *
 * What it measures, per action (a burst of input after at least {@link AfkMacroDetector#MIN_GAP} idle ticks):
 * <ul>
 *   <li>period: the interval between the starts, to the tick;</li>
 *   <li>closed cycle: the action leaves and comes back exactly where it started (rotation to 1e-3 degrees,
 *       position to {@link AfkMacroDetector#CLOSE_POS} blocks), with no wall, sneak or push in the way;</li>
 *   <li>repeated shape: rotation bursts identical tick by tick (1e-3 degrees);</li>
 *   <li>spin: the same rotation delta every tick;</li>
 *   <li>reaction: after a hit, an action that does not come back proves someone is at the keyboard and clears
 *       the evidence.</li>
 * </ul>
 * Humans: away from the keyboard, present and moving now and then, anti-AFK done by hand with a rhythm, digging a
 * row, a farm between walls, fishing, attack held on a generator, a mouse sensor trembling, an AFK pool. Macros:
 * exact period, random jitter on interval and amplitude,
 * closed loop, external tools (millisecond timing, mouse counts), continuous walking with periodic turns, spin.
 *
 * the pitch goes to a {@link SensitivityResolver} as on the server,
 * warmed by the mouse used before the session. Humans: standing still looking around, a trembling hand, low FPS,
 * zoom and a sensitivity change, controller drift and taps, digging and building by hand. Macros: an anti-AFK module
 * that each 4-7 ticks swings the hand or turns the yaw (any amount) or the pitch (up to 5 degrees) in one tick, with
 * the enabled gestures in every mix, also right after joining with nothing locked yet.
 *
 * Arguments: human sessions per profile, macro sessions per profile, minutes per session, input (1 = PLAYER_INPUT
 * keys known, 0 = movement only).
 */
public final class AfkSim {

    static final int K_FWD = 1;
    static final int K_BACK = 2;
    static final int K_LEFT = 4;
    static final int K_RIGHT = 8;
    static final int K_JUMP = 16;
    static final int K_SNEAK = 32;

    /** One tick of input. */
    static final class Cmd {
        int keys;
        int mdx;
        int mdy;
        float setYaw = Float.NaN;
        float setPitch = Float.NaN;
        /** Added to the yaw this tick (a gamepad stick). */
        float addYaw;
        /** Added to the pitch this tick (a gamepad stick), clamped to [-90, 90]. */
        float addPitch;
        boolean swing;
    }

    /** What the detector sees at the end of a client tick. */
    static final class Tick {
        float yaw;
        float pitch;
        double x;
        double y;
        double z;
        boolean collision;
        int keys;
        boolean swing;
        boolean excluded;
        boolean pushed;
        boolean stimulus;
    }

    // =====================================================================
    //  Body: vanilla-like ground movement
    // =====================================================================

    static final class Body {
        double x;
        double y;
        double z;
        double vx;
        double vy;
        double vz;
        float yaw;
        float pitch;
        boolean onGround = true;
        boolean collision;
        double minX = -1.0e9;
        double maxX = 1.0e9;
        double minZ = -1.0e9;
        double maxZ = 1.0e9;
        /** Vanilla mouse factor: (slider * 0.6 + 0.2)^3 * 8. */
        double mouseFactor;
        /** a zoom scales the mouse (the spyglass by exactly 1/8, zoom mods by their own factor). */
        double zoom = 1.0;

        void mouse(int dx, int dy) {
            if (dx == 0 && dy == 0) {
                return;
            }
            double m = mouseFactor * zoom;
            float f = (float) (dy * m) * 0.15F;
            float g = (float) (dx * m) * 0.15F;
            pitch = Math.max(-90.0F, Math.min(90.0F, pitch + f));
            yaw = yaw + g;
        }

        void step(int keys) {
            if (Math.abs(vx) < 0.003) {
                vx = 0.0;
            }
            if (Math.abs(vz) < 0.003) {
                vz = 0.0;
            }
            boolean ground = onGround;
            if ((keys & K_JUMP) != 0 && ground) {
                vy = 0.42;
            }
            float fwd = ((keys & K_FWD) != 0 ? 1.0F : 0.0F) - ((keys & K_BACK) != 0 ? 1.0F : 0.0F);
            float side = ((keys & K_LEFT) != 0 ? 1.0F : 0.0F) - ((keys & K_RIGHT) != 0 ? 1.0F : 0.0F);
            if ((keys & K_SNEAK) != 0) {
                fwd *= 0.3F;
                side *= 0.3F;
            }
            fwd *= 0.98F;
            side *= 0.98F;
            double speed = ground ? 0.1 : 0.02;
            double len2 = (double) side * side + (double) fwd * fwd;
            if (len2 >= 1.0e-7) {
                double ix = side;
                double iz = fwd;
                if (len2 > 1.0) {
                    double len = Math.sqrt(len2);
                    ix /= len;
                    iz /= len;
                }
                ix *= speed;
                iz *= speed;
                double s = Math.sin(yaw * Math.PI / 180.0);
                double c = Math.cos(yaw * Math.PI / 180.0);
                vx += ix * c - iz * s;
                vz += iz * c + ix * s;
            }
            collision = false;
            double nx = x + vx;
            if (nx < minX) {
                nx = minX;
                vx = 0.0;
                collision = true;
            } else if (nx > maxX) {
                nx = maxX;
                vx = 0.0;
                collision = true;
            }
            double nz = z + vz;
            if (nz < minZ) {
                nz = minZ;
                vz = 0.0;
                collision = true;
            } else if (nz > maxZ) {
                nz = maxZ;
                vz = 0.0;
                collision = true;
            }
            x = nx;
            z = nz;
            y += vy;
            if (y <= 0.0) {
                y = 0.0;
                vy = 0.0;
                onGround = true;
            } else {
                onGround = false;
                vy = (vy - 0.08) * 0.98;
            }
            double drag = ground ? 0.546 : 0.91;
            vx *= drag;
            vz *= drag;
        }
    }

    // =====================================================================
    //  Detector: the check's own (dev.prisma.ac.check.world.AfkMacroDetector)
    // =====================================================================

    /** Factory values of the check (config.yml, section afkmacro). */
    static final AfkMacroDetector FACTORY = new AfkMacroDetector();

    /**
     * Feeds the check's detector what the server sees at the end of a client tick. Also the player's own
     * sensitivity resolver, fed like PlayerData does (pitch only, not at the clamp, deltas from 0.02 to 30 degrees),
     * with the give-up of the quantization check (4 failed relearns out of combat: the bench is all out of combat).
     */
    static final class Detector {
        final AfkMacroDetector d = new AfkMacroDetector();
        final SensitivityResolver res = new SensitivityResolver();
        final boolean keysKnown;
        float lastPitch = Float.NaN;
        int idleFailures;

        Detector(boolean keysKnown) {
            this.keysKnown = keysKnown;
        }

        /** A pitch movement from one rotation packet to the next, as PlayerData.feedResolver. */
        void feedPitch(float from, float to) {
            if (Math.abs(from) >= 89.99F || Math.abs(to) >= 89.99F) {
                return;
            }
            double delta = Math.abs((double) to - (double) from);
            if (delta < 0.02 || delta > 30.0) {
                return;
            }
            boolean broken = res.feed(delta, Math.max(Math.abs(from), Math.abs(to)));
            if (res.isLocked()) {
                idleFailures = 0;
            }
            if (broken && res.getRelearnFailures() > 0 && ++idleFailures >= 4) {
                res.giveUp();
                idleFailures = 0;
            }
        }

        /** The mouse used before the session: about 30 pitch movements on the player's own grid. */
        void warm(SplittableRandom wr, double mouseFactor, float pitch) {
            float p = pitch;
            for (int i = 0; i < 30; i++) {
                int cy = (1 + wr.nextInt(40)) * (wr.nextBoolean() ? 1 : -1);
                if (Math.abs(p) > 50.0F) {
                    cy = p > 0.0F ? -Math.abs(cy) : Math.abs(cy);
                }
                float np = Math.max(-90.0F, Math.min(90.0F, p + (float) (cy * mouseFactor) * 0.15F));
                feedPitch(p, np);
                p = np;
            }
            lastPitch = Float.NaN;
        }

        /** @return the rule that fired on this tick, or null. */
        String tick(Tick in) {
            if (!Float.isNaN(lastPitch)) {
                feedPitch(lastPitch, in.pitch);
            }
            lastPitch = in.pitch;
            if (in.excluded) {
                d.reset(); // the check does the same when a tick is not judged
                return null;
            }
            int keys = keysKnown ? in.keys & ~K_SNEAK : 0;
            int rule = d.tick(in.yaw, in.pitch, in.x, in.y, in.z, in.collision, keys, (in.keys & K_SNEAK) != 0,
                    in.swing, in.pushed, in.stimulus, res.getQuantum(), res.getUncertainty(), true);
            switch (rule) {
                case AfkMacroDetector.PERIOD:
                    return "periodo";
                case AfkMacroDetector.CLOSED:
                    return "chiuso";
                case AfkMacroDetector.SHAPE:
                    return "forma";
                case AfkMacroDetector.SPIN:
                    return "spin";
                case AfkMacroDetector.RANDOM:
                    return d.randomPure ? "casuale-asse" : "casuale";
                default:
                    return null;
            }
        }
    }

    // =====================================================================
    //  Behaviours
    // =====================================================================

    abstract static class Agent {
        final ArrayDeque<Cmd> q = new ArrayDeque<>();
        SplittableRandom r;
        Body b;
        long nextAt;
        boolean excluded;
        /** the resolver before the session: 1 locked on the mouse, 0 never locked, -1 locked 85% of the time. */
        int warm = -1;
        /** milliseconds between frames (low FPS: the mouse turns the view only on a frame), 0 = every tick. */
        double frameMs;

        Cmd next(long t) {
            if (q.isEmpty() && t >= nextAt) {
                schedule(t);
            }
            return q.poll();
        }

        abstract void schedule(long t);

        /** A hit: humans at the keyboard react, macros don't. */
        void onHit(long t) {
        }

        // ---- helpers
        void pause(int n) {
            for (int i = 0; i < n; i++) {
                q.add(new Cmd());
            }
        }

        void hold(int keys, int n) {
            for (int i = 0; i < n; i++) {
                Cmd c = new Cmd();
                c.keys = keys;
                q.add(c);
            }
        }

        /** Human mouse move of (cx, cy) counts over n ticks: bell-shaped speed, a bit of tremor. */
        void look(int cx, int cy, int n, int keys, double tremor) {
            int doneX = 0;
            int doneY = 0;
            n = Math.max(1, n);
            for (int i = 1; i <= n; i++) {
                double s = (1.0 - Math.cos(Math.PI * i / n)) / 2.0;
                int tx = (int) Math.round(cx * s);
                int ty = (int) Math.round(cy * s);
                Cmd c = new Cmd();
                c.mdx = tx - doneX;
                c.mdy = ty - doneY;
                if (r.nextDouble() < tremor) {
                    c.mdx += r.nextBoolean() ? 1 : -1;
                }
                if (r.nextDouble() < tremor) {
                    c.mdy += r.nextBoolean() ? 1 : -1;
                }
                c.keys = keys;
                doneX = tx;
                doneY = ty;
                q.add(c);
            }
        }

        /** Mod-style rotation: from the current view to yaw+dYaw / pitch+dPitch over n ticks, absolute values. */
        void turnTo(float baseYaw, float basePitch, float dYaw, float dPitch, int n, int keys) {
            n = Math.max(1, n);
            for (int i = 1; i <= n; i++) {
                Cmd c = new Cmd();
                c.setYaw = baseYaw + dYaw * i / n;
                c.setPitch = basePitch + dPitch * i / n;
                c.keys = keys;
                q.add(c);
            }
        }

        static int opposite(int key) {
            switch (key) {
                case K_FWD:
                    return K_BACK;
                case K_BACK:
                    return K_FWD;
                case K_LEFT:
                    return K_RIGHT;
                default:
                    return K_LEFT;
            }
        }

        int counts(double degrees) {
            return (int) Math.round(degrees / (b.mouseFactor * 0.15));
        }

        int gauss(double mean, double sd, int min) {
            return Math.max(min, (int) Math.round(mean + r.nextGaussian() * sd));
        }

        long expo(double mean) {
            return (long) Math.ceil(-Math.log(1.0 - r.nextDouble()) * mean);
        }
    }

    /** Away from the keyboard: nothing, except the desk bumping the mouse now and then. */
    static final class Away extends Agent {
        @Override
        void schedule(long t) {
            int n = 1 + r.nextInt(2);
            for (int i = 0; i < n; i++) {
                Cmd c = new Cmd();
                c.mdx = r.nextInt(5) - 2;
                c.mdy = r.nextInt(3) - 1;
                q.add(c);
            }
            nextAt = t + n + expo(6 * 1200);
        }
    }

    /** At the keyboard, idle, moving now and then: looking around, a key, a jump, a click. */
    static class Present extends Agent {
        double meanGap = 150;

        @Override
        void schedule(long t) {
            randomAction();
            nextAt = t + q.size() + 10 + expo(meanGap);
        }

        void randomAction() {
            double p = r.nextDouble();
            if (p < 0.30) {
                int cx = counts(r.nextGaussian() * 35.0);
                int cy = counts(r.nextGaussian() * 8.0);
                look(cx, cy, 4 + (int) (Math.abs(cx * b.mouseFactor * 0.15) / 8.0), 0, 0.15);
                if (r.nextDouble() < 0.35) {
                    pause(r.nextInt(40));
                    int bx = -(int) Math.round(cx * (1.0 + r.nextGaussian() * 0.07) + r.nextGaussian() * 3.0);
                    int by = -(int) Math.round(cy * (1.0 + r.nextGaussian() * 0.07) + r.nextGaussian() * 2.0);
                    look(bx, by, 4 + (int) (Math.abs(bx * b.mouseFactor * 0.15) / 8.0), 0, 0.15);
                }
            } else if (p < 0.50) {
                int[] dirs = {K_FWD, K_FWD, K_FWD, K_BACK, K_LEFT, K_RIGHT};
                int k = dirs[r.nextInt(dirs.length)];
                int d = gauss(5, 2.5, 1);
                hold(k, d);
                if (r.nextDouble() < 0.35) {
                    pause(r.nextInt(9));
                    hold(opposite(k), Math.max(1, (int) Math.round(d + r.nextGaussian() * 1.2)));
                }
            } else if (p < 0.62) {
                hold(K_JUMP, 1 + r.nextInt(3));
            } else if (p < 0.70) {
                hold(K_SNEAK, 2 + r.nextInt(29));
            } else if (p < 0.80) {
                int cx = counts(r.nextGaussian() * 30.0);
                int n = 5 + r.nextInt(36);
                look(cx, counts(r.nextGaussian() * 5.0), n, K_FWD, 0.15);
            } else if (p < 0.90) {
                int n = 1 + (r.nextDouble() < 0.4 ? r.nextInt(4) : 0);
                for (int i = 0; i < n; i++) {
                    Cmd c = new Cmd();
                    c.swing = true;
                    q.add(c);
                    pause(2 + r.nextInt(4));
                }
            } else {
                pause(1); // hotbar, inventory, chat: nothing the movement shows
            }
        }

        boolean reacted;

        @Override
        void onHit(long t) {
            reacted = r.nextDouble() < 0.85;
            if (reacted) {
                q.clear();
                pause(6 + r.nextInt(20));
                int cx = counts((r.nextBoolean() ? 1 : -1) * (60.0 + r.nextDouble() * 120.0));
                look(cx, counts(r.nextGaussian() * 10.0), 6 + r.nextInt(8), 0, 0.15);
                if (r.nextDouble() < 0.5) {
                    hold(K_BACK, gauss(6, 2, 1));
                }
                nextAt = t + q.size() + 10 + expo(meanGap);
            }
        }
    }

    /**
     * Anti-AFK done by hand: bouts of the same small movement with a human rhythm. The beat runs on a clock in
     * milliseconds (tapping keeps a few percent of variation) and the key presses last a time in milliseconds, so
     * the ticks they cover depend on where the tick boundary falls, as on a real client.
     */
    static final class Rhythmic extends Present {
        /** -1: bouts of any kind with breaks in between; otherwise this one movement for the whole session. */
        final int fixedType;
        int type;
        double periodMs;
        double cv;
        double tapMs;
        double amp;
        int left;
        boolean phase;
        boolean resting;
        double clockMs;

        Rhythmic() {
            this(-1);
        }

        Rhythmic(int fixedType) {
            this.fixedType = fixedType;
        }

        int tap() {
            double ms = tapMs * (1.0 + r.nextGaussian() * 0.08);
            return Math.max(1, (int) Math.floor(ms / 50.0 + r.nextDouble()));
        }

        @Override
        void schedule(long t) {
            if (left <= 0) {
                if (fixedType < 0 && !resting && r.nextDouble() < 0.3) {
                    resting = true; // a break between bouts: the player does something else
                    randomAction();
                    nextAt = t + q.size() + 10 + expo(400);
                    return;
                }
                resting = false;
                type = fixedType >= 0 ? fixedType : r.nextInt(6);
                periodMs = 50.0 * (fixedType >= 0 ? 40 + r.nextInt(41) : 14 + r.nextInt(37));
                cv = fixedType >= 0 ? 0.03 + r.nextDouble() * 0.02 : 0.03 + r.nextDouble() * 0.07;
                tapMs = 100.0 + r.nextInt(151);
                amp = 5.0 + r.nextDouble() * 35.0;
                left = fixedType >= 0 ? Integer.MAX_VALUE : 15 + r.nextInt(66);
                clockMs = t * 50.0 + r.nextDouble() * 50.0;
            }
            left--;
            phase = !phase;
            switch (type) {
                case 0: // W then S in the same action
                    hold(K_FWD, tap());
                    pause(r.nextInt(3));
                    hold(K_BACK, tap());
                    break;
                case 1: // A, then D on the next beat
                    hold(phase ? K_LEFT : K_RIGHT, tap());
                    break;
                case 2: { // mouse left and back in the same action
                    int cx = counts(amp * (1.0 + r.nextGaussian() * 0.06));
                    look(cx, 0, gauss(4, 1, 2), 0, 0.1);
                    pause(r.nextInt(4));
                    look(-(int) Math.round(cx * (1.0 + r.nextGaussian() * 0.06) + r.nextGaussian() * 1.5), 0,
                            gauss(4, 1, 2), 0, 0.1);
                    break;
                }
                case 3: // jump taps
                    hold(K_JUMP, tap());
                    break;
                case 4: // sneak taps
                    hold(K_SNEAK, tap());
                    break;
                default: // W and S on alternate beats
                    hold(phase ? K_FWD : K_BACK, tap());
                    break;
            }
            clockMs += periodMs * (1.0 + r.nextGaussian() * cv);
            nextAt = Math.max(t + 1, (long) Math.ceil(clockMs / 50.0));
        }

        @Override
        void onHit(long t) {
            super.onHit(t);
            if (reacted) {
                left = 0; // the bout is over
            }
        }
    }

    /** Gamepad (controller mods): while the stick is held the view turns by the same amount every tick. */
    static final class Gamepad extends Agent {
        float speed;

        void stick(float perTick, int n, int keys) {
            for (int i = 0; i < n; i++) {
                Cmd c = new Cmd();
                c.addYaw = perTick;
                c.keys = keys;
                q.add(c);
            }
        }

        @Override
        void schedule(long t) {
            if (speed == 0.0F) {
                speed = 4.0F + r.nextFloat() * 10.0F;
            }
            double p = r.nextDouble();
            if (p < 0.5) {
                float tilt = r.nextDouble() < 0.6 ? 1.0F : 0.3F + r.nextFloat() * 0.6F;
                float s = (r.nextBoolean() ? 1 : -1) * speed * tilt;
                int n = gauss(8, 4, 1);
                stick(s, n, 0);
                if (r.nextDouble() < 0.5) {
                    pause(r.nextInt(30));
                    stick(-s, Math.max(1, n + (int) Math.round(r.nextGaussian() * 1.2)), 0);
                }
            } else if (p < 0.8) {
                int n = gauss(20, 10, 3);
                hold(K_FWD, n / 2);
                stick((r.nextBoolean() ? 1 : -1) * speed, gauss(4, 2, 1), K_FWD);
                hold(K_FWD, n / 2);
            } else {
                hold(K_JUMP, 1);
            }
            nextAt = t + q.size() + 10 + expo(150);
        }

        @Override
        void onHit(long t) {
            if (r.nextDouble() < 0.85) {
                q.clear();
                pause(6 + r.nextInt(20));
                stick((r.nextBoolean() ? 1 : -1) * speed, gauss(12, 4, 3), 0);
                nextAt = t + q.size() + 10 + expo(150);
            }
        }
    }

    static final int MIN_ONSET = 11;

    /** Digging a tunnel by hand: hold attack, step forward, adjust the aim. */
    static final class Digger extends Agent {
        int blocks;

        @Override
        void schedule(long t) {
            int breakTicks = 6 + r.nextInt(4);
            for (int i = 0; i < breakTicks; i++) {
                Cmd c = new Cmd();
                c.swing = true;
                q.add(c);
            }
            blocks++;
            if (blocks % 2 == 0) {
                look(0, counts(-25.0 + r.nextGaussian() * 3.0), gauss(3, 1, 1), 0, 0.2);
                hold(K_FWD, gauss(5, 1, 2));
            } else {
                look(counts(r.nextGaussian() * 2.0), counts(25.0 + r.nextGaussian() * 3.0), gauss(3, 1, 1), 0, 0.2);
            }
            pause(r.nextInt(4));
            nextAt = t + q.size();
            if (r.nextDouble() < 0.01) {
                nextAt += expo(600); // a break
            }
        }
    }

    /** A crop row between two walls: step to the next crop, harvest, at the end walk back. */
    static final class Farmer extends Agent {
        int pos;
        int dir = 1;

        @Override
        void schedule(long t) {
            b.minX = -0.3;
            b.maxX = 8.3;
            if ((dir > 0 && pos >= 8) || (dir < 0 && pos <= 0)) {
                dir = -dir;
                look(counts(180.0 + r.nextGaussian() * 4.0), counts(r.nextGaussian() * 3.0), gauss(8, 2, 3), 0, 0.15);
                pause(r.nextInt(6));
            }
            hold(K_FWD, gauss(5, 0.8, 2));
            pause(4 + r.nextInt(6));
            for (int i = 0; i < 2; i++) {
                Cmd c = new Cmd();
                c.swing = true;
                q.add(c);
                pause(3 + r.nextInt(4));
            }
            pos += dir;
            nextAt = t + q.size() + r.nextInt(8);
            if (r.nextDouble() < 0.02) {
                nextAt += expo(800);
            }
        }
    }

    /** Fishing by hand: cast, wait for a random bite, reel, sometimes adjust the aim. */
    static final class Fisher extends Agent {
        @Override
        void schedule(long t) {
            Cmd cast = new Cmd();
            cast.swing = true;
            q.add(cast);
            int bite = 100 + r.nextInt(501);
            pause(bite + 20 + r.nextInt(60) + 5 + r.nextInt(11));
            Cmd reel = new Cmd();
            reel.swing = true;
            q.add(reel);
            pause(5 + r.nextInt(16));
            if (r.nextDouble() < 0.3) {
                look(counts(r.nextGaussian() * 3.0), counts(r.nextGaussian() * 2.0), gauss(3, 1, 1), 0, 0.2);
            }
            nextAt = t + q.size();
        }
    }

    /**
     * Attack held by a weight on the mouse button in front of a block that grows back (a cobblestone or basalt
     * generator, a block pushed back by a piston clock): legit AFK. The block comes back every {@code regen} server
     * ticks, the client sees it after the ping (jitter 0-5 ms) at its own tick boundary and breaks it in
     * {@code dig} ticks, with a swing every tick. Nothing else moves.
     */
    static final class Generator extends Agent {
        int regen;
        int dig;
        double phaseMs;
        double serverMs;

        @Override
        void schedule(long t) {
            if (regen == 0) {
                regen = 20 + r.nextInt(41);
                dig = 1 + r.nextInt(6);
                phaseMs = r.nextDouble() * 50.0;
                serverMs = t * 50.0;
            } else {
                for (int i = 0; i < dig; i++) {
                    Cmd c = new Cmd();
                    c.swing = true;
                    q.add(c);
                }
            }
            serverMs += regen * 50.0;
            double arrive = serverMs + r.nextDouble() * 5.0 - phaseMs;
            nextAt = Math.max(t + q.size(), (long) Math.ceil(arrive / 50.0));
        }
    }

    /**
     * Away from the keyboard with a mouse whose sensor trembles on the desk: one count and back on two ticks in a
     * row, every few seconds, always on the same axis and in the same order (the worst case for the shape rule).
     */
    static final class Tremor extends Agent {
        int axis = -1;
        int sign;

        @Override
        void schedule(long t) {
            if (axis < 0) {
                axis = r.nextInt(2);
                sign = r.nextBoolean() ? 1 : -1;
            }
            Cmd a = new Cmd();
            Cmd c = new Cmd();
            if (axis == 0) {
                a.mdx = sign;
                c.mdx = -sign;
            } else {
                a.mdy = sign;
                c.mdy = -sign;
            }
            q.add(a);
            q.add(c);
            nextAt = t + 2 + 20 + expo(60);
        }
    }

    // ---- humans standing still who turn the view (the worst cases for the random-gesture rule)

    /**
     * Standing and awake, looking around without walking. A flick lasts a time in milliseconds and the tick boundary
     * falls anywhere, so a short one is turned in a single tick. A quarter of the looks are sideways only and one in
     * ten up or down only, with no tremor on the other axis (the worst case: they look like one axis of a macro).
     */
    static class Looker extends Agent {
        double meanGap = 60;
        boolean lowFps;

        Looker() {
        }

        Looker(boolean lowFps) {
            this.lowFps = lowFps;
        }

        @Override
        void schedule(long t) {
            if (lowFps && frameMs == 0.0) {
                double[] fps = {150.0, 200.0, 250.0, 350.0, 500.0};
                frameMs = fps[r.nextInt(fps.length)];
            }
            before(t);
            lookOnce(1.0);
            if (r.nextDouble() < 0.3) {
                pause(r.nextInt(20));
                lookOnce(1.0);
            }
            nextAt = t + q.size() + 3 + expo(meanGap);
        }

        /** Called before each look (zoom, sensitivity). */
        void before(long t) {
        }

        void lookOnce(double scale) {
            double yaw = r.nextGaussian() * 35.0 * scale;
            double pitch = r.nextGaussian() * 8.0 * scale;
            double p = r.nextDouble();
            double tremor = 0.15;
            if (p < 0.25) {
                pitch = 0.0;
                tremor = 0.0;
            } else if (p < 0.35) {
                yaw = 0.0;
                tremor = 0.0;
            }
            if (Math.abs(b.pitch + pitch) > 80.0) {
                pitch = -pitch;
            }
            int cx = counts(yaw);
            int cy = counts(pitch);
            double ms = Math.max(20.0, 60.0 + 3.5 * (Math.abs(yaw) + Math.abs(pitch)) / scale + r.nextGaussian() * 20.0);
            int n = Math.max(1, (int) Math.floor(ms / 50.0 + r.nextDouble()));
            look(cx, cy, n, 0, tremor);
        }

        @Override
        int counts(double degrees) {
            return (int) Math.round(degrees / (b.mouseFactor * b.zoom * 0.15));
        }
    }

    /** The hand on the mouse trembles: one or two counts on one axis in one tick, often, and a real look now and then. */
    static final class HandTremor extends Looker {
        @Override
        void schedule(long t) {
            if (r.nextDouble() < 0.1) {
                lookOnce(1.0);
            } else {
                Cmd c = new Cmd();
                int n = (1 + r.nextInt(2)) * (r.nextBoolean() ? 1 : -1);
                if (r.nextBoolean()) {
                    c.mdx = n;
                } else {
                    c.mdy = n;
                }
                q.add(c);
            }
            nextAt = t + q.size() + 2 + r.nextInt(14);
        }
    }

    /**
     * Zoom while standing (a zoom mod or the spyglass): for 2-10 s the mouse is scaled by 0.1-0.5 (the spyglass by
     * exactly 1/8) and the looks are small and slow.
     */
    static final class Zoomer extends Looker {
        long zoomUntil = -1;

        Zoomer(boolean lowFps) {
            super(lowFps);
        }

        @Override
        void before(long t) {
            if (b.zoom != 1.0 && t >= zoomUntil) {
                b.zoom = 1.0;
            } else if (b.zoom == 1.0 && r.nextDouble() < 0.3) {
                b.zoom = r.nextDouble() < 0.3 ? 0.125 : 0.1 + r.nextDouble() * 0.4;
                zoomUntil = t + 40 + r.nextInt(161);
            }
        }

        @Override
        void lookOnce(double scale) {
            super.lookOnce(b.zoom != 1.0 ? 0.2 : scale);
        }
    }

    /** Changes the sensitivity slider in the middle of the session (once or twice), then goes on looking around. */
    static final class SensChange extends Looker {
        long changeAt = -1;
        int changes;

        @Override
        void before(long t) {
            if (changeAt < 0) {
                changeAt = t + expo(15 * 1200);
            }
            if (changes < 2 && t >= changeAt) {
                double slider = 0.15 + r.nextDouble() * 0.7;
                double f = slider * 0.6 + 0.2;
                b.mouseFactor = f * f * f * 8.0;
                changes++;
                changeAt = t + expo(15 * 1200);
            }
        }
    }

    /** Building by hand while standing: a quick look at the next spot, a place, now and then a step. */
    static final class Builder extends Agent {
        @Override
        void schedule(long t) {
            int n = gauss(3, 1, 1);
            look(counts(r.nextGaussian() * 25.0), counts(r.nextGaussian() * 15.0), n, 0, 0.15);
            pause(r.nextInt(4));
            Cmd use = new Cmd();
            use.swing = true;
            q.add(use);
            if (r.nextDouble() < 0.2) {
                int[] dirs = {K_FWD, K_BACK, K_LEFT, K_RIGHT};
                hold(dirs[r.nextInt(4)], gauss(3, 1, 1));
            }
            nextAt = t + q.size() + 2 + r.nextInt(10);
            if (r.nextDouble() < 0.02) {
                nextAt += expo(600); // a break
            }
        }
    }

    /**
     * Controller whose stick drifts past the dead zone: a small turn every tick that the stick's converter makes
     * jitter between neighbouring levels, and real stick turns now and then. The mouse never locked a grid.
     */
    static final class ControllerDrift extends Agent {
        float speed;
        double levelYaw;
        double levelPitch;

        ControllerDrift() {
            warm = 0;
        }

        float level(double base) {
            return (float) (Math.round(base + r.nextGaussian() * 0.6) * speed / 127.0);
        }

        @Override
        void schedule(long t) {
            if (speed == 0.0F) {
                speed = 4.0F + r.nextFloat() * 10.0F;
                levelYaw = (r.nextBoolean() ? 1 : -1) * (1.0 + r.nextDouble() * 5.0);
                levelPitch = r.nextBoolean() ? 0.0 : (r.nextBoolean() ? 1 : -1) * (1.0 + r.nextDouble() * 3.0);
            }
            boolean turn = r.nextDouble() < 0.3;
            int n = turn ? gauss(8, 4, 1) : 20 + r.nextInt(81);
            float s = (r.nextBoolean() ? 1 : -1) * speed * (0.3F + r.nextFloat() * 0.7F);
            for (int i = 0; i < n; i++) {
                Cmd c = new Cmd();
                c.addYaw = turn ? s : level(levelYaw);
                c.addPitch = Math.abs(b.pitch) > 80.0F ? 0.0F : level(levelPitch);
                q.add(c);
            }
            nextAt = t + q.size();
        }
    }

    /**
     * Controller after the mouse (the resolver had locked the mouse grid): short taps of the stick, one tick, on one
     * axis, mixed with held turns.
     */
    static final class ControllerTaps extends Agent {
        float speed;

        ControllerTaps() {
            warm = 1;
        }

        @Override
        void schedule(long t) {
            if (speed == 0.0F) {
                speed = 4.0F + r.nextFloat() * 10.0F;
            }
            float s = (r.nextBoolean() ? 1 : -1) * speed * (0.3F + r.nextFloat() * 0.7F);
            boolean yaw = r.nextDouble() < 0.7 || Math.abs(b.pitch) > 70.0F;
            if (r.nextBoolean()) {
                Cmd c = new Cmd();
                if (yaw) {
                    c.addYaw = s;
                } else {
                    c.addPitch = s * 0.5F;
                }
                q.add(c);
            } else {
                int n = gauss(6, 3, 2);
                for (int i = 0; i < n; i++) {
                    Cmd c = new Cmd();
                    if (yaw) {
                        c.addYaw = s;
                    } else {
                        c.addPitch = s * 0.3F;
                    }
                    q.add(c);
                }
            }
            nextAt = t + q.size() + 3 + expo(40);
        }
    }

    /** AFK pool: the water moves the player around, nothing is judged. */
    static final class Pool extends Agent {
        Pool() {
            excluded = true;
        }

        @Override
        void schedule(long t) {
            hold(K_FWD, 0);
            b.vx += 0.05;
            nextAt = t + 40;
        }
    }

    // ---- macros

    /** Exact period, the same action every time. */
    static final class MacroExact extends Agent {
        final int kind;
        final int period;

        MacroExact(int kind, int period) {
            this.kind = kind;
            this.period = period;
        }

        @Override
        void schedule(long t) {
            switch (kind) {
                case 0:
                    hold(K_JUMP, 1);
                    break;
                case 1:
                    hold(K_FWD, 5);
                    hold(K_BACK, 5);
                    break;
                case 2: {
                    float y = b.yaw;
                    float p = b.pitch;
                    turnTo(y, p, 45.0F, 0.0F, 1, 0);
                    turnTo(y, p, 0.0F, 0.0F, 1, 0);
                    break;
                }
                case 3:
                    hold(K_SNEAK, 2);
                    break;
                default: { // hardware mouse jiggler: one count and back
                    Cmd a = new Cmd();
                    a.mdx = 1;
                    q.add(a);
                    Cmd c = new Cmd();
                    c.mdx = -1;
                    q.add(c);
                    break;
                }
            }
            nextAt = t + period;
        }
    }

    /** Random interval and amplitude. */
    static final class MacroJitter extends Agent {
        final int kind;
        final boolean walled;

        MacroJitter(int kind) {
            this(kind, false);
        }

        /** @param walled stands in a one-block hole: every step hits a wall. */
        MacroJitter(int kind, boolean walled) {
            this.kind = kind;
            this.walled = walled;
        }

        @Override
        void schedule(long t) {
            if (walled) {
                b.minX = -0.05;
                b.maxX = 0.05;
                b.minZ = -0.05;
                b.maxZ = 0.05;
            }
            int k = kind;
            if (k == 3) {
                k = r.nextInt(6) + 10; // mixed: any of the actions below
            }
            long gap;
            switch (k) {
                case 0:
                    hold(K_JUMP, 1);
                    gap = 25 + r.nextInt(31);
                    break;
                case 1: {
                    int d = 3 + r.nextInt(6);
                    hold(K_FWD, d);
                    hold(K_BACK, d);
                    gap = 35 + r.nextInt(51);
                    break;
                }
                case 2: {
                    float y = b.yaw;
                    float p = b.pitch;
                    float dy = (r.nextBoolean() ? 1 : -1) * (10.0F + r.nextFloat() * 80.0F);
                    float dp = (r.nextFloat() - 0.5F) * 20.0F;
                    turnTo(y, p, dy, dp, 1 + r.nextInt(6), 0);
                    pause(r.nextInt(11));
                    q.add(absolute(y, p));
                    gap = 50 + r.nextInt(101);
                    break;
                }
                case 10:
                    hold(K_JUMP, 1);
                    gap = 20 + r.nextInt(181);
                    break;
                case 11: {
                    int d = 3 + r.nextInt(6);
                    hold(K_FWD, d);
                    hold(K_BACK, d);
                    gap = 20 + r.nextInt(181);
                    break;
                }
                case 12: {
                    int d = 3 + r.nextInt(6);
                    hold(K_LEFT, d);
                    hold(K_RIGHT, d);
                    gap = 20 + r.nextInt(181);
                    break;
                }
                case 13: {
                    float y = b.yaw;
                    float p = b.pitch;
                    turnTo(y, p, (r.nextBoolean() ? 1 : -1) * (10.0F + r.nextFloat() * 80.0F), 0.0F,
                            1 + r.nextInt(6), 0);
                    q.add(absolute(y, p));
                    gap = 20 + r.nextInt(181);
                    break;
                }
                case 14:
                    hold(K_SNEAK, 1 + r.nextInt(10));
                    gap = 20 + r.nextInt(181);
                    break;
                default: {
                    Cmd c = new Cmd();
                    c.swing = true;
                    q.add(c);
                    gap = 20 + r.nextInt(181);
                    break;
                }
            }
            nextAt = t + Math.max(MIN_ONSET, gap);
        }

        static Cmd absolute(float yaw, float pitch) {
            Cmd c = new Cmd();
            c.setYaw = yaw;
            c.setPitch = pitch;
            return c;
        }
    }

    /** Random actions that never go back: a jump, a new direction, a few steps, at random times. */
    static final class MacroWander extends Agent {
        @Override
        void schedule(long t) {
            double p = r.nextDouble();
            if (p < 0.3) {
                hold(K_JUMP, 1);
            } else if (p < 0.6) {
                Cmd c = new Cmd();
                c.setYaw = (float) (r.nextDouble() * 360.0 - 180.0);
                c.setPitch = (float) (r.nextDouble() * 30.0 - 15.0);
                q.add(c);
            } else if (p < 0.9) {
                int[] dirs = {K_FWD, K_BACK, K_LEFT, K_RIGHT};
                hold(dirs[r.nextInt(4)], 2 + r.nextInt(9));
            } else {
                hold(K_SNEAK, 1 + r.nextInt(10));
            }
            nextAt = t + Math.max(MIN_ONSET, 20 + r.nextInt(181));
        }
    }

    /** External macro (key presses and mouse counts timed in milliseconds): ticks off by one. */
    static final class MacroExternal extends Agent {
        final boolean jitter;
        long nextMs;

        MacroExternal(boolean jitter) {
            this.jitter = jitter;
        }

        int ticks(double ms) {
            // the tick boundary falls anywhere: a press of ms lasts floor or ceil of ms/50 ticks
            double phase = r.nextDouble();
            return Math.max(1, (int) Math.floor(ms / 50.0 + phase));
        }

        @Override
        void schedule(long t) {
            boolean mouse = r.nextBoolean();
            if (mouse) {
                int n = jitter ? 50 + r.nextInt(250) : 150;
                int split = 1 + r.nextInt(3);
                for (int i = 0; i < split; i++) {
                    Cmd c = new Cmd();
                    c.mdx = n / split + (i == 0 ? n % split : 0);
                    q.add(c);
                }
                pause(ticks(jitter ? 100 + r.nextInt(300) : 200));
                for (int i = 0; i < split; i++) {
                    Cmd c = new Cmd();
                    c.mdx = -(n / split + (i == 0 ? n % split : 0));
                    q.add(c);
                }
            } else {
                double ms = jitter ? 150 + r.nextInt(250) : 250;
                hold(K_FWD, ticks(ms));
                hold(K_BACK, ticks(ms));
            }
            double gapMs = jitter ? 1000 + r.nextInt(3001) : 3000;
            gapMs += r.nextGaussian() * 8.0; // the OS timer
            nextAt = t + Math.max(MIN_ONSET, ticks(gapMs));
        }
    }

    /** Closed loop: a square of steps and a turn and back. */
    static final class MacroSquare extends Agent {
        final boolean jitter;

        MacroSquare(boolean jitter) {
            this.jitter = jitter;
        }

        @Override
        void schedule(long t) {
            int k = jitter ? 3 + r.nextInt(8) : 6;
            hold(K_FWD, k);
            hold(K_RIGHT, k);
            hold(K_BACK, k);
            hold(K_LEFT, k);
            float y = b.yaw;
            float p = b.pitch;
            float dy = jitter ? (r.nextBoolean() ? 1 : -1) * (10.0F + r.nextFloat() * 60.0F) : 30.0F;
            turnTo(y, p, dy, jitter ? (r.nextFloat() - 0.5F) * 30.0F : 10.0F, jitter ? 1 + r.nextInt(5) : 3, 0);
            turnTo(y + dy, p, -dy, 0.0F, jitter ? 1 + r.nextInt(5) : 3, 0);
            q.add(MacroJitter.absolute(y, p));
            nextAt = t + (jitter ? 60 + r.nextInt(141) : 120);
        }
    }

    /** Continuous: W held, a fixed turn every N ticks (walks in a square forever). */
    static final class MacroWalkTurn extends Agent {
        @Override
        void schedule(long t) {
            float y = b.yaw;
            Cmd c = new Cmd();
            c.keys = K_FWD;
            c.setYaw = y + 90.0F;
            c.setPitch = b.pitch;
            q.add(c);
            hold(K_FWD, 19);
            nextAt = t + 20;
        }
    }

    /** Spin: the same yaw step every tick. */
    static final class MacroSpin extends Agent {
        @Override
        void schedule(long t) {
            Cmd c = new Cmd();
            c.setYaw = b.yaw + 12.0F;
            c.setPitch = b.pitch;
            q.add(c);
            nextAt = t + 1;
        }
    }

    /**
     * an anti-AFK module that does one random gesture every 4-7 ticks (the behaviour of LiquidBounce
     * AntiAFK "Random Interaction", watched in game, no code of it): one of the enabled gestures, picked uniformly.
     * Yaw: the yaw plus a random amount in [-180, 180], set in one tick, never wrapped, the pitch exactly the same.
     * Pitch: the pitch plus [-5, 5], clamped, the yaw exactly the same. Swing: only when the arm is not swinging
     * already (a swing lasts 6 ticks). No correction to the mouse grid.
     */
    static final class MacroRandomInteraction extends Agent {
        final boolean swing;
        final boolean yaw;
        final boolean pitch;
        long lastSwing = -100;

        MacroRandomInteraction(boolean swing, boolean yaw, boolean pitch, int warm) {
            this.swing = swing;
            this.yaw = yaw;
            this.pitch = pitch;
            this.warm = warm;
        }

        @Override
        void schedule(long t) {
            int[] on = new int[3];
            int n = 0;
            if (swing) {
                on[n++] = 0;
            }
            if (yaw) {
                on[n++] = 1;
            }
            if (pitch) {
                on[n++] = 2;
            }
            Cmd c = new Cmd();
            switch (on[r.nextInt(n)]) {
                case 0:
                    if (t - lastSwing >= 6) {
                        c.swing = true;
                        lastSwing = t;
                    }
                    break;
                case 1:
                    c.setYaw = b.yaw + (float) (r.nextDouble() * 360.0 - 180.0);
                    c.setPitch = b.pitch;
                    break;
                default:
                    c.setYaw = b.yaw;
                    c.setPitch = Math.max(-90.0F, Math.min(90.0F, b.pitch + (float) (r.nextDouble() * 10.0 - 5.0)));
                    break;
            }
            q.add(c);
            nextAt = t + 4 + r.nextInt(4);
        }
    }

    // =====================================================================
    //  Profiles and the run
    // =====================================================================

    interface Factory {
        Agent make();
    }

    record Profile(String name, boolean macro, Factory factory) {
    }

    static List<Profile> profiles() {
        List<Profile> list = new ArrayList<>();
        list.add(new Profile("umano lontano dalla tastiera", false, Away::new));
        list.add(new Profile("umano presente, si muove ogni tanto", false, Present::new));
        list.add(new Profile("umano anti-AFK a mano (ritmo)", false, Rhythmic::new));
        list.add(new Profile("umano W poi S a mano, sempre", false, () -> new Rhythmic(0)));
        list.add(new Profile("umano mouse e ritorno a mano, sempre", false, () -> new Rhythmic(2)));
        list.add(new Profile("umano con il controller", false, Gamepad::new));
        list.add(new Profile("umano scava una galleria", false, Digger::new));
        list.add(new Profile("umano raccolto tra due muri", false, Farmer::new));
        list.add(new Profile("umano pesca a mano", false, Fisher::new));
        list.add(new Profile("umano attacco tenuto su un generatore", false, Generator::new));
        list.add(new Profile("umano AFK, sensore che trema", false, Tremor::new));
        list.add(new Profile("umano in piscina AFK (escluso)", false, Pool::new));
        list.add(new Profile("umano fermo che si guarda intorno", false, Looker::new));
        list.add(new Profile("umano fermo, pochi FPS (2-7)", false, () -> new Looker(true)));
        list.add(new Profile("umano mano che trema sul mouse", false, HandTremor::new));
        list.add(new Profile("umano zoom e cannocchiale", false, () -> new Zoomer(false)));
        list.add(new Profile("umano zoom con pochi FPS", false, () -> new Zoomer(true)));
        list.add(new Profile("umano cambia sensibilita'", false, SensChange::new));
        list.add(new Profile("umano costruisce a mano", false, Builder::new));
        list.add(new Profile("umano controller con deriva", false, ControllerDrift::new));
        list.add(new Profile("umano controller dopo il mouse, tocchi", false, ControllerTaps::new));
        list.add(new Profile("macro esatta: salto ogni 2 s", true, () -> new MacroExact(0, 40)));
        list.add(new Profile("macro esatta: W/S ogni 3 s", true, () -> new MacroExact(1, 60)));
        list.add(new Profile("macro esatta: giro e ritorno 5 s", true, () -> new MacroExact(2, 100)));
        list.add(new Profile("macro esatta: sneak ogni 1.5 s", true, () -> new MacroExact(3, 30)));
        list.add(new Profile("jiggler: 1 scatto e ritorno 30 s", true, () -> new MacroExact(4, 600)));
        list.add(new Profile("macro jitter: salto 25-55 tick", true, () -> new MacroJitter(0)));
        list.add(new Profile("macro jitter: W/S 3-8 tick", true, () -> new MacroJitter(1)));
        list.add(new Profile("macro jitter: giro 10-90 e ritorno", true, () -> new MacroJitter(2)));
        list.add(new Profile("macro jitter: azione a caso 1-10 s", true, () -> new MacroJitter(3)));
        list.add(new Profile("macro esterna ms: tasti/mouse 3 s", true, () -> new MacroExternal(false)));
        list.add(new Profile("macro esterna ms: jitter 1-4 s", true, () -> new MacroExternal(true)));
        list.add(new Profile("ciclo chiuso: quadrato e giro", true, () -> new MacroSquare(false)));
        list.add(new Profile("ciclo chiuso jitter", true, () -> new MacroSquare(true)));
        list.add(new Profile("continua: W e giro di 90 ogni 1 s", true, MacroWalkTurn::new));
        list.add(new Profile("spin: 12 gradi a tick", true, MacroSpin::new));
        list.add(new Profile("limite: macro W/S in una buca", true, () -> new MacroJitter(1, true)));
        list.add(new Profile("limite: macro a caso senza ritorno", true, MacroWander::new));
        list.add(new Profile("LB casuale 4-7: swing+yaw+pitch", true,
                () -> new MacroRandomInteraction(true, true, true, 1)));
        list.add(new Profile("LB casuale 4-7: yaw+pitch", true,
                () -> new MacroRandomInteraction(false, true, true, 1)));
        list.add(new Profile("LB casuale 4-7: swing+pitch", true,
                () -> new MacroRandomInteraction(true, false, true, 1)));
        list.add(new Profile("LB casuale 4-7: solo pitch", true,
                () -> new MacroRandomInteraction(false, false, true, 1)));
        list.add(new Profile("LB casuale 4-7: swing+yaw", true,
                () -> new MacroRandomInteraction(true, true, false, 1)));
        list.add(new Profile("LB casuale 4-7: appena entrato", true,
                () -> new MacroRandomInteraction(true, true, true, 0)));
        return list;
    }

    /** @return {first flag tick or -1, flags, presence resets}; rules counted into {@code rules}. */
    static long[] session(Profile p, long seed, long ticks, boolean keysKnown, TreeMap<String, Integer> rules) {
        SplittableRandom r = new SplittableRandom(seed);
        Body b = new Body();
        double slider = 0.15 + r.nextDouble() * 0.7;
        double f = slider * 0.6 + 0.2;
        b.mouseFactor = f * f * f * 8.0;
        b.yaw = (float) (r.nextDouble() * 360.0 - 180.0);
        b.pitch = (float) (r.nextDouble() * 40.0 - 20.0);
        Agent a = p.factory().make();
        a.r = r;
        a.b = b;
        a.nextAt = r.nextInt(200);
        Detector d = new Detector(keysKnown);
        // a stream of its own, so the other profiles keep their sessions
        SplittableRandom wr = new SplittableRandom(seed ^ 0x5DEECE66DL);
        if (a.warm == 1 || (a.warm < 0 && wr.nextDouble() < 0.85)) {
            d.warm(wr, b.mouseFactor, b.pitch);
        }
        int pendX = 0;
        int pendY = 0;
        double frameClock = 0.0;
        long nextHit = a.expo(4 * 1200);
        long pushedUntil = -1;
        long first = -1;
        long flags = 0;
        Tick tk = new Tick();
        for (long t = 0; t < ticks; t++) {
            boolean hit = t == nextHit;
            if (hit) {
                double ang = r.nextDouble() * Math.PI * 2.0;
                b.vx += 0.4 * Math.cos(ang);
                b.vz += 0.4 * Math.sin(ang);
                b.vy = 0.36;
                b.onGround = false;
                pushedUntil = t + 30;
                a.onHit(t);
                nextHit = t + 1 + a.expo(4 * 1200);
            }
            Cmd c = a.next(t);
            int keys = 0;
            boolean swing = false;
            if (c != null) {
                if (!Float.isNaN(c.setYaw)) {
                    b.yaw = c.setYaw;
                    b.pitch = c.setPitch;
                }
                b.yaw += c.addYaw;
                if (c.addPitch != 0.0F) {
                    b.pitch = Math.max(-90.0F, Math.min(90.0F, b.pitch + c.addPitch));
                }
                if (a.frameMs > 0.0) {
                    pendX += c.mdx;
                    pendY += c.mdy;
                } else {
                    b.mouse(c.mdx, c.mdy);
                }
                keys = c.keys;
                swing = c.swing;
            }
            if (a.frameMs > 0.0 && (t + 1) * 50.0 >= frameClock) {
                b.mouse(pendX, pendY); // low FPS: the counts of the last frame turn the view at once
                pendX = 0;
                pendY = 0;
                frameClock = Math.max(frameClock, t * 50.0) + a.frameMs * (1.0 + r.nextGaussian() * 0.1);
            }
            b.step(keys);
            tk.yaw = b.yaw;
            tk.pitch = b.pitch;
            tk.x = b.x;
            tk.y = b.y;
            tk.z = b.z;
            tk.collision = b.collision;
            tk.keys = keys;
            tk.swing = swing;
            tk.excluded = a.excluded;
            tk.pushed = t <= pushedUntil;
            tk.stimulus = hit;
            String rule = d.tick(tk);
            if (rule != null) {
                flags++;
                rules.merge(rule, 1, Integer::sum);
                if (first < 0) {
                    first = t;
                }
                if (p.macro()) {
                    break;
                }
            }
        }
        AfkMacroDetector m = d.d;
        return new long[]{first, flags, m.presenceResets, m.maxEqual, m.maxClosed, m.maxShape, m.maxSpin,
                m.maxRandomOff, m.maxPureRun, m.maxRhythm, m.maxSnapRun};
    }

    public static void main(String[] args) {
        int humanSessions = args.length > 0 ? Integer.parseInt(args[0]) : 40;
        int macroSessions = args.length > 1 ? Integer.parseInt(args[1]) : 20;
        int minutes = args.length > 2 ? Integer.parseInt(args[2]) : 30;
        boolean keysKnown = args.length <= 3 || !args[3].equals("0");
        long ticks = minutes * 1200L;
        System.out.printf(Locale.ROOT, "afk: %d human and %d macro sessions per profile, %d minutes each; keys %s%n",
                humanSessions, macroSessions, minutes, keysKnown ? "known (PLAYER_INPUT)" : "unknown");
        System.out.printf(Locale.ROOT, "%-38s %9s %10s %22s  %s%n", "profile", "sessions", "flagged",
                "first flag s (med/max)", "rules");
        boolean ok = true;
        int humanFlagged = 0;
        int macroMissed = 0;
        for (Profile p : profiles()) {
            int n = p.macro() ? macroSessions : humanSessions;
            TreeMap<String, Integer> rules = new TreeMap<>();
            int flagged = 0;
            long[] firsts = new long[n];
            int nf = 0;
            long resets = 0;
            long[] near = new long[8];
            long[] lowest = new long[4];
            Arrays.fill(lowest, Long.MAX_VALUE);
            for (int s = 0; s < n; s++) {
                long seed = 0x9E3779B97F4A7C15L * (s + 1) + p.name().hashCode();
                long[] res = session(p, seed, ticks, keysKnown, rules);
                if (res[0] >= 0) {
                    flagged++;
                    firsts[nf++] = res[0];
                }
                resets += res[2];
                for (int k = 0; k < 8; k++) {
                    near[k] = Math.max(near[k], res[3 + k]);
                }
                for (int k = 0; k < 4; k++) {
                    lowest[k] = Math.min(lowest[k], res[7 + k]);
                }
            }
            String time = "-";
            if (nf > 0) {
                long[] f = Arrays.copyOf(firsts, nf);
                Arrays.sort(f);
                time = String.format(Locale.ROOT, "%.0f / %.0f", f[nf / 2] / 20.0, f[nf - 1] / 20.0);
            }
            String margin = p.macro() ? "" : String.format(Locale.ROOT, "  max run: period %d/%d, closed %d/%d,"
                            + " shape %d/%d, spin %d/%d", near[0], FACTORY.periodN, near[1], FACTORY.closedScore,
                    near[2], FACTORY.shapeN, near[3], FACTORY.spinN);
            // the three signals of the random gestures (max for humans, max and min for macros)
            margin += p.macro()
                    ? String.format(Locale.ROOT, "  random (max/min): off grid %d/%d, one axis %d/%d,"
                            + " rhythm 4-7 %d/%d, snaps %d/%d", near[4], lowest[0], near[5], lowest[1], near[6],
                    lowest[2], near[7], lowest[3])
                    : String.format(Locale.ROOT, "  random: off grid %d/%d, one axis %d/%d, rhythm 4-7 %d,"
                            + " snaps %d", near[4], FACTORY.randomN, near[5], FACTORY.pureN, near[6], near[7]);
            System.out.printf(Locale.ROOT, "%-38s %9d %10d %22s  %s%s%s%n", p.name(), n, flagged, time,
                    rules.isEmpty() ? "-" : rules.toString(),
                    resets > 0 ? "  (reactions " + resets + ")" : "", margin);
            if (!p.macro() && flagged > 0) {
                ok = false;
                humanFlagged += flagged;
            }
            if (p.macro() && flagged < n) {
                macroMissed += n - flagged;
            }
        }
        System.out.printf(Locale.ROOT, "humans flagged: %d; macro sessions missed: %d%n", humanFlagged, macroMissed);
        System.out.println(ok ? "AFK: ALL OK" : "AFK: SOMETHING IS WRONG");
        if (!ok) {
            System.exit(1);
        }
    }
}
