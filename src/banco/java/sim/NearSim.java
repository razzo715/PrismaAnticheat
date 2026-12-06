package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.aim.FixedRangeCheck;
import dev.prisma.ac.check.combat.StillSnapCheck;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * BENCH - near other players without ever hitting one.
 *
 * The aim checks used to start only after the first hit. With the engagement by distance they also look at a player
 * who merely stands within {@code engageDistance} blocks of someone, so the people who are NOT fighting become the
 * risk: a crowded spawn, friends talking, someone who follows a passer-by with the eyes or builds next to others.
 * {@link AuraSim} cannot say anything about them (one target, always a fight), hence this bench: a hand that moves
 * the mouse in whole counts, read once per frame, with flicks that last what a hand needs (minimum jerk, any phase
 * inside the tick, an aim error and a correction), pursuit with the delay of the eye, pans and rests, among players
 * who walk, wander, stand and jump. Nobody is ever hit, so every judged tick comes from the engagement by distance.
 *
 * The humans must stay at 0 flags on the checks that use the engagement. The cheat scenes are LiquidBounce's Aimbot
 * (the same model as {@link AuraSim}) against a target that stays just out of reach: every click is a miss, the
 * fight never "starts" and before engageDistance nothing was judged.
 *
 * The ticks arrive 50 ms apart (no network model): stillsnap's guard on the arrival of the ticks never fires here.
 *
 * <pre>
 *   ./gradlew bancoAura --args="vicino 20 120"          only this bench
 *   -PauraArgs="-Dnear.extra=buffer=3,minAngle=3"       extra stillsnap settings for every run
 *   -PauraArgs="-Dnear.trace=true"                      every one-tick turn counted, with scene and session
 *   -PauraArgs="-Dnear.fixed=true"                      fixedrange's lock events and bands, with scene and tick
 * </pre>
 */
public final class NearSim {

    private static final double EYE = 1.62;
    private static final double GROUND = 64.0;
    private static final double WALK = 0.2159;
    private static final double SPRINT = 0.2806;
    private static final boolean TRACE = Boolean.getBoolean("near.trace");
    private static final boolean FIXED = Boolean.getBoolean("near.fixed");

    /** The checks that use (or will use) the engagement by distance: a human never flags them here. */
    private static final Set<String> ENGAGED = Set.of("stillsnap", "lockpoint", "reaction", "fixedrange");

    enum Scene {
        PASSANTI(true, "follows passers-by with the eyes"),
        FOLLA(true, "crowded spawn, looks around"),
        AMICI(true, "glances from one friend to another"),
        COSTRUISCE(true, "builds or digs close to others"),
        FERMO(true, "mouse still, the others cross the crosshair"),
        SEGUE(true, "follows a friend who walks"),
        DUELLO_A_VUOTO(true, "chases an opponent out of reach, empty clicks"),
        AIMBOT_VUOTO(false, "LB Aimbot Linear 180, target out of reach"),
        AIMBOT60_VUOTO(false, "LB Aimbot Linear 30-60, target out of reach");

        final boolean human;
        final String label;

        Scene(boolean human, String label) {
            this.human = human;
            this.label = label;
        }
    }

    // ------------------------------------------------------------------------------------------------ the others

    private static final int WANDER = 0;
    private static final int CHORD = 1;
    private static final int STRAFE = 2;
    private static final int LEAD = 3;

    /** Another player of the scene. */
    private static final class Other {
        final int id;
        final int kind;
        double x;
        double y = GROUND;
        double z;
        double vy;
        /** past[k]: where it was k ticks ago. */
        final double[][] past = new double[4][3];
        // walking
        double toX;
        double toZ;
        double speed = WALK;
        int pause;
        double homeX;
        double homeZ;
        double range;
        double passMin;
        double passMax;
        // around the observer
        double angle;
        double radius;
        double radiusTo;
        double radiusMin;
        double radiusMax;
        int dir;
        int turnIn;

        Other(int id, int kind) {
            this.id = id;
            this.kind = kind;
        }
    }

    // ------------------------------------------------------------------------------------------------ the hand

    /** The view as the client keeps it: floats, turned by whole mouse counts once per frame. */
    private static final class Hand {
        final double mouseF;
        final double quantum;
        final double frameMs;
        float yaw;
        float pitch;
        /** Where the hand wants the view (continuous; the yaw is not wrapped). */
        double wantYaw;
        double wantPitch;
        private double originYaw;
        private double originPitch;
        private long countsYaw;
        private long countsPitch;
        private double nextFrame;

        Hand(Random rnd, double yaw0, double pitch0) {
            // the sensitivity slider of the session, as in AuraSim
            double slider = rnd.nextDouble() < 0.33 ? 0.5 : (10 + rnd.nextInt(123)) / 142.0;
            double sd = slider * 0.6F + 0.2F;
            mouseF = sd * sd * sd * 8.0;
            quantum = mouseF * 0.15F;
            frameMs = 1000.0 / new int[]{60, 75, 120, 144, 165, 240}[rnd.nextInt(6)];
            yaw = (float) yaw0;
            pitch = (float) pitch0;
            wantYaw = originYaw = yaw;
            wantPitch = originPitch = pitch;
        }

        private float turn(long counts) {
            return (float) (counts * mouseF) * 0.15F;
        }

        /** The frames up to {@code now}: each one reads the counts the mouse made since the one before. */
        void frames(double now) {
            while (nextFrame <= now) {
                nextFrame += frameMs;
                long cy = Math.round((wantYaw - originYaw) / quantum);
                long cp = Math.round((wantPitch - originPitch) / quantum);
                if (cy != countsYaw) {
                    yaw += turn(cy - countsYaw);
                    countsYaw = cy;
                }
                if (cp != countsPitch) {
                    float next = pitch + turn(cp - countsPitch);
                    countsPitch = cp;
                    if (next > 90.0F || next < -90.0F) {
                        // the view stops at the pole: the hand starts again from there
                        next = Math.max(-90.0F, Math.min(90.0F, next));
                        wantPitch = originPitch = next;
                        countsPitch = 0;
                    }
                    pitch = next;
                }
            }
        }

        /** A module turns the real view by whole counts: the hand finds itself there. */
        void push(long cy, long cp) {
            yaw += turn(cy);
            float next = Math.max(-90.0F, Math.min(90.0F, pitch + turn(cp)));
            double movedPitch = next - pitch;
            pitch = next;
            originYaw += cy * quantum;
            wantYaw += cy * quantum;
            originPitch += movedPitch;
            wantPitch += movedPitch;
        }
    }

    /** Where to look right now: {@code out[0]} yaw in (-180, 180], {@code out[1]} pitch. */
    private interface Aim {
        void at(double[] out);
    }

    private static final int REST = 0;
    private static final int FLICK = 1;
    private static final int PAN = 2;
    private static final int PURSUE = 3;

    /** One movement of the hand. */
    private static final class Act {
        final int kind;
        double ms;
        Aim aim;
        boolean exact;
        double panYaw;
        double panPitch;
        double start;
        double fromYaw;
        double fromPitch;
        double toYaw;
        double toPitch;

        Act(int kind, double ms) {
            this.kind = kind;
            this.ms = ms;
        }
    }

    /** What one session produced. */
    static final class Result {
        final Map<String, Integer> flags = new TreeMap<>();
        int judged;
        int events;
    }

    // ------------------------------------------------------------------------------------------------ one session

    private static final class Sim {
        final Scene scene;
        final Random rnd;
        final Hand hand;
        final List<Other> others = new ArrayList<>();
        final ArrayDeque<Act> queue = new ArrayDeque<>();
        final double[] tmp = new double[2];
        Act act;
        int tick;
        /** How far into the tick the hand is (0..1): the others and the eyes are drawn in between. */
        double frac;
        double obsX;
        double obsZ;
        double prevObsX;
        double prevObsZ;
        double obsVx;
        double obsVz;
        int obsTurnIn;
        final double homeYaw;
        final double homePitch;
        // the hand of this session
        final double flickA;
        final double flickB;
        final double errRatio;
        final double delay;
        final double gain;
        final double feed;
        final double tremor;
        final double catchUp;
        // pursuit
        final double[] bufYaw = new double[512];
        final double[] bufPitch = new double[512];
        double lastDelYaw;
        double lastDelPitch;
        double velYaw;
        double velPitch;
        double noiseYaw;
        double noisePitch;
        double lastCatch = -1e9;
        // clicks
        boolean mining;
        boolean clicking;
        int nextClick;
        final List<Integer> swingTicks = new ArrayList<>();
        Other friend;
        // LiquidBounce's Aimbot (AuraSim's model)
        final boolean aimbot;
        final double abLo;
        final double abHi;
        final double abLazy;
        final double abSloppy;
        final double abBlind;
        boolean abResting = true;
        int abStretch;
        int abClickAt = -1;
        int abHeld;
        int lastClickTick = -100;
        int abRolledFor = -1;
        boolean abBlindNow;

        Sim(Scene scene, long seed) {
            this.scene = scene;
            this.rnd = new Random(seed * 7919L + scene.ordinal() * 104729L + 84L);
            homeYaw = rnd.nextDouble() * 360.0 - 180.0;
            homePitch = rnd.nextDouble() * 15.0;
            hand = new Hand(rnd, homeYaw, homePitch);
            flickA = 55.0 + rnd.nextDouble() * 85.0;
            flickB = 6.0 + rnd.nextDouble() * 18.0;
            errRatio = 0.03 + rnd.nextDouble() * 0.05;
            delay = 120.0 + rnd.nextDouble() * 100.0;
            gain = 6.0 + rnd.nextDouble() * 6.0;
            feed = 0.7 + rnd.nextDouble() * 0.3;
            tremor = 1.0 + rnd.nextDouble() * 4.0;
            catchUp = 5.0 + rnd.nextDouble() * 5.0;
            aimbot = !scene.human;
            abLo = scene == Scene.AIMBOT60_VUOTO ? 30.0 : 180.0;
            abHi = scene == Scene.AIMBOT60_VUOTO ? 60.0 : 180.0;
            abLazy = aimbot ? 0.05 + rnd.nextDouble() * 0.25 : 0.0;
            abSloppy = aimbot ? 3.0 + rnd.nextDouble() * 9.0 : 0.0;
            abBlind = aimbot ? 0.05 + rnd.nextDouble() * 0.25 : 0.0;
            populate();
            // the scene has been going on for a while when the session starts
            for (int i = 0; i < 100; i++) {
                world();
                observer();
            }
        }

        // ---- the scene ----

        private void populate() {
            int id = 100;
            switch (scene) {
                case PASSANTI:
                case FERMO:
                    for (int i = 0; i < 6; i++) {
                        Other o = new Other(id++, CHORD);
                        o.range = 12.0;
                        o.passMin = scene == Scene.FERMO ? 0.8 : 1.5;
                        o.passMax = scene == Scene.FERMO ? 5.0 : 6.0;
                        double a = rnd.nextDouble() * Math.PI * 2.0;
                        o.x = o.range * Math.cos(a);
                        o.z = o.range * Math.sin(a);
                        nextChord(o);
                        others.add(o);
                    }
                    break;
                case FOLLA:
                    crowd(id, 6 + rnd.nextInt(7), 8.0);
                    break;
                case AMICI: {
                    int n = 2 + rnd.nextInt(2);
                    double apart = 25.0 + rnd.nextDouble() * 45.0;
                    for (int i = 0; i < n; i++) {
                        Other o = new Other(id++, WANDER);
                        double bearing = Math.toRadians(homeYaw + (i - (n - 1) / 2.0) * apart);
                        double r = 2.5 + rnd.nextDouble() * 2.5;
                        o.x = o.homeX = -r * Math.sin(bearing);
                        o.z = o.homeZ = r * Math.cos(bearing);
                        o.toX = o.x;
                        o.toZ = o.z;
                        o.range = 0.8;
                        o.pause = rnd.nextInt(200);
                        others.add(o);
                    }
                    break;
                }
                case COSTRUISCE:
                    crowd(id, 3 + rnd.nextInt(3), 6.0);
                    mining = rnd.nextBoolean();
                    break;
                case SEGUE: {
                    Other lead = new Other(id++, LEAD);
                    lead.x = lead.toX = 3.0;
                    others.add(lead);
                    friend = lead;
                    crowd(id, 4, 10.0);
                    break;
                }
                default: {
                    // the opponent strafes around the observer, just out of reach
                    Other foe = new Other(id++, STRAFE);
                    foe.radiusMin = scene.human ? 3.6 : 3.7;
                    foe.radiusMax = scene.human ? 5.0 : 4.2;
                    foe.radius = foe.radiusTo = foe.radiusMin + rnd.nextDouble() * (foe.radiusMax - foe.radiusMin);
                    foe.angle = rnd.nextDouble() * Math.PI * 2.0;
                    foe.speed = WALK;
                    foe.x = foe.radius * Math.cos(foe.angle);
                    foe.z = foe.radius * Math.sin(foe.angle);
                    others.add(foe);
                    friend = foe;
                    crowd(id, rnd.nextInt(3), 8.0);
                    clicking = scene.human;
                    break;
                }
            }
        }

        private void crowd(int firstId, int n, double range) {
            int id = firstId + others.size() * 0;
            for (Other taken : others) {
                id = Math.max(id, taken.id + 1);
            }
            for (int i = 0; i < n; i++) {
                Other o = new Other(id++, WANDER);
                double a = rnd.nextDouble() * Math.PI * 2.0;
                double r = 1.5 + rnd.nextDouble() * (range - 1.5);
                o.x = o.toX = r * Math.cos(a);
                o.z = o.toZ = r * Math.sin(a);
                o.range = range;
                o.pause = rnd.nextInt(120);
                others.add(o);
            }
        }

        /** A new straight walk across the circle, passing at passMin..passMax blocks from its centre. */
        private void nextChord(Other o) {
            double a = Math.atan2(o.z, o.x);
            double pass = o.passMin + rnd.nextDouble() * (o.passMax - o.passMin);
            double b = a + Math.PI + (rnd.nextBoolean() ? 1.0 : -1.0) * 2.0 * Math.asin(pass / o.range);
            o.toX = o.range * Math.cos(b);
            o.toZ = o.range * Math.sin(b);
            o.speed = rnd.nextDouble() < 0.3 ? SPRINT : WALK;
        }

        /** One step toward the destination; true on arrival. */
        private static boolean walk(Other o) {
            double dx = o.toX - o.x;
            double dz = o.toZ - o.z;
            double dist = Math.hypot(dx, dz);
            if (dist <= o.speed) {
                o.x = o.toX;
                o.z = o.toZ;
                return true;
            }
            o.x += dx / dist * o.speed;
            o.z += dz / dist * o.speed;
            return false;
        }

        /** The others move one tick. */
        private void world() {
            for (Other o : others) {
                for (int k = 3; k > 0; k--) {
                    System.arraycopy(o.past[k - 1], 0, o.past[k], 0, 3);
                }
                o.past[0][0] = o.x;
                o.past[0][1] = o.y;
                o.past[0][2] = o.z;
                switch (o.kind) {
                    case WANDER:
                        if (o.pause > 0) {
                            o.pause--;
                            if (o.y == GROUND && rnd.nextDouble() < 0.01) {
                                o.vy = 0.42;
                            }
                        } else if (walk(o)) {
                            o.pause = 20 + rnd.nextInt(100);
                            for (int tries = 0; tries < 5; tries++) {
                                double a = rnd.nextDouble() * Math.PI * 2.0;
                                double step = 1.0 + rnd.nextDouble() * 3.0;
                                double tx = o.x + step * Math.cos(a);
                                double tz = o.z + step * Math.sin(a);
                                double fromHome = Math.hypot(tx - o.homeX, tz - o.homeZ);
                                if (fromHome > o.range) {
                                    tx = o.homeX + (tx - o.homeX) / fromHome * o.range;
                                    tz = o.homeZ + (tz - o.homeZ) / fromHome * o.range;
                                }
                                if (Math.hypot(tx - obsX, tz - obsZ) >= 1.2) {
                                    o.toX = tx;
                                    o.toZ = tz;
                                    break;
                                }
                            }
                        }
                        break;
                    case CHORD:
                        if (walk(o)) {
                            nextChord(o);
                        }
                        break;
                    case LEAD:
                        if (o.pause > 0) {
                            o.pause--;
                        } else if (walk(o)) {
                            o.pause = rnd.nextDouble() < 0.3 ? rnd.nextInt(40) : 0;
                            double a = rnd.nextDouble() * Math.PI * 2.0;
                            double r = rnd.nextDouble() * 8.0;
                            o.toX = r * Math.cos(a);
                            o.toZ = r * Math.sin(a);
                            o.speed = rnd.nextDouble() < 0.25 ? SPRINT : WALK;
                        } else if (o.y == GROUND && o.speed == SPRINT && rnd.nextDouble() < 0.1) {
                            o.vy = 0.42;
                        }
                        break;
                    default:
                        if (--o.turnIn <= 0) {
                            o.dir = rnd.nextDouble() < 0.15 ? 0 : rnd.nextBoolean() ? 1 : -1;
                            o.turnIn = 8 + rnd.nextInt(35);
                            o.radiusTo = o.radiusMin + rnd.nextDouble() * (o.radiusMax - o.radiusMin);
                        }
                        o.radius += Math.max(-0.05, Math.min(0.05, o.radiusTo - o.radius));
                        o.angle += o.dir * o.speed / o.radius;
                        o.x = obsX + o.radius * Math.cos(o.angle);
                        o.z = obsZ + o.radius * Math.sin(o.angle);
                        if (o.y == GROUND && rnd.nextDouble() < 0.03) {
                            o.vy = 0.42;
                        }
                        break;
                }
                if (o.vy != 0.0 || o.y > GROUND) {
                    o.y += o.vy;
                    o.vy = (o.vy - 0.08) * 0.98;
                    if (o.y <= GROUND) {
                        o.y = GROUND;
                        o.vy = 0.0;
                    }
                }
            }
        }

        /** The observer moves one tick. */
        private void observer() {
            prevObsX = obsX;
            prevObsZ = obsZ;
            if (scene == Scene.SEGUE) {
                double dx = friend.x - obsX;
                double dz = friend.z - obsZ;
                double dist = Math.hypot(dx, dz);
                if (dist > 3.5) {
                    double step = Math.min(WALK, dist - 3.0);
                    obsX += dx / dist * step;
                    obsZ += dz / dist * step;
                }
            } else if (scene == Scene.DUELLO_A_VUOTO || aimbot) {
                if (--obsTurnIn <= 0) {
                    obsTurnIn = 10 + rnd.nextInt(30);
                    double speed = rnd.nextDouble() < 0.3 ? 0.0 : 0.1 + rnd.nextDouble() * (WALK - 0.1);
                    double a = Math.hypot(obsX, obsZ) > 3.0 ? Math.atan2(-obsZ, -obsX) : rnd.nextDouble() * Math.PI * 2.0;
                    obsVx = speed * Math.cos(a);
                    obsVz = speed * Math.sin(a);
                }
                obsX += obsVx;
                obsZ += obsVz;
            }
        }

        // ---- where to look ----

        private void angles(double px, double py, double pz, double[] out) {
            double ex = prevObsX + (obsX - prevObsX) * frac;
            double ez = prevObsZ + (obsZ - prevObsZ) * frac;
            double dx = px - ex;
            double dy = py - (GROUND + EYE);
            double dz = pz - ez;
            out[0] = Math.toDegrees(Math.atan2(-dx, dz));
            out[1] = -Math.toDegrees(Math.atan2(dy, Math.hypot(dx, dz)));
        }

        /** A point of the body of a player, as the client draws it right now. */
        private Aim on(Other o) {
            double up = 0.9 + rnd.nextDouble() * 0.7;
            double sx = (rnd.nextDouble() - 0.5) * 0.3;
            double sz = (rnd.nextDouble() - 0.5) * 0.3;
            return out -> angles(o.past[3][0] + (o.past[2][0] - o.past[3][0]) * frac + sx,
                    o.past[3][1] + (o.past[2][1] - o.past[3][1]) * frac + up,
                    o.past[3][2] + (o.past[2][2] - o.past[3][2]) * frac + sz, out);
        }

        private Aim spot(double x, double y, double z) {
            return out -> angles(x, y, z, out);
        }

        private static Aim fixed(double yaw, double pitch) {
            double y = wrap(yaw);
            double p = Math.max(-89.0, Math.min(89.0, pitch));
            return out -> {
                out[0] = y;
                out[1] = p;
            };
        }

        private Other pick(double maxDistance) {
            List<Other> close = new ArrayList<>();
            for (Other o : others) {
                if (Math.hypot(o.x - obsX, o.z - obsZ) <= maxDistance) {
                    close.add(o);
                }
            }
            return close.isEmpty() ? null : close.get(rnd.nextInt(close.size()));
        }

        // ---- the movements of the hand ----

        private Act rest(double ms) {
            return new Act(REST, Math.max(1.0, ms));
        }

        private Act flick(Aim aim, boolean exact) {
            Act a = new Act(FLICK, 1.0);
            a.aim = aim;
            a.exact = exact;
            return a;
        }

        private Act pan(double yawPerSecond, double pitchPerSecond, double ms) {
            Act a = new Act(PAN, ms);
            a.panYaw = yawPerSecond;
            a.panPitch = pitchPerSecond;
            return a;
        }

        private Act pursue(Aim aim, double ms) {
            Act a = new Act(PURSUE, Math.max(1.0, ms));
            a.aim = aim;
            return a;
        }

        /** A flick with its aim error and, most times, the small correction a moment later. */
        private void glance(Aim aim, double correct) {
            queue.add(flick(aim, false));
            if (rnd.nextDouble() < correct) {
                queue.add(rest(110 + rnd.nextInt(140)));
                queue.add(flick(aim, true));
            }
        }

        /** What the player does next (called when the hand has nothing left to do). */
        private void script() {
            double r = rnd.nextDouble();
            switch (scene) {
                case PASSANTI: {
                    Other o = r < 0.55 ? pick(10.0) : null;
                    if (o != null) {
                        Aim a = on(o);
                        glance(a, 0.6);
                        queue.add(rnd.nextDouble() < 0.7 ? pursue(a, 600 + rnd.nextInt(2400)) : rest(200 + rnd.nextInt(1300)));
                    } else if (r < 0.8) {
                        queue.add(flick(fixed(homeYaw + rnd.nextGaussian() * 15.0, homePitch + rnd.nextGaussian() * 5.0), false));
                        queue.add(rest(500 + rnd.nextInt(3500)));
                    } else if (r < 0.9) {
                        lookAround();
                    } else {
                        queue.add(rest(500 + rnd.nextInt(3500)));
                    }
                    break;
                }
                case FOLLA: {
                    Other o = r < 0.5 ? pick(8.0) : null;
                    if (o != null) {
                        Aim a = on(o);
                        glance(a, 0.6);
                        queue.add(rnd.nextBoolean() ? pursue(a, 300 + rnd.nextInt(1700)) : rest(200 + rnd.nextInt(1800)));
                    } else if (r < 0.75) {
                        queue.add(flick(fixed(hand.yaw + (rnd.nextDouble() - 0.5) * 240.0, rnd.nextDouble() * 35.0 - 10.0), false));
                        queue.add(rest(200 + rnd.nextInt(1800)));
                    } else if (r < 0.9) {
                        lookAround();
                    } else {
                        queue.add(rest(300 + rnd.nextInt(2700)));
                    }
                    break;
                }
                case AMICI: {
                    if (r < 0.9) {
                        Other o = others.get(rnd.nextInt(others.size()));
                        if (o == friend) {
                            o = others.get((others.indexOf(o) + 1) % others.size());
                        }
                        friend = o;
                        glance(on(o), 0.5);
                        queue.add(rest(rnd.nextDouble() < 0.25 ? 150 + rnd.nextInt(350) : 500 + rnd.nextInt(2000)));
                    } else {
                        queue.add(flick(fixed(hand.yaw + (rnd.nextDouble() - 0.5) * 120.0, rnd.nextDouble() * 50.0 - 10.0), false));
                        queue.add(rest(300 + rnd.nextInt(1500)));
                    }
                    break;
                }
                case COSTRUISCE: {
                    Other o = r >= 0.8 && r < 0.95 ? pick(7.0) : null;
                    if (o != null) {
                        glance(on(o), 0.5);
                        queue.add(rest(300 + rnd.nextInt(1200)));
                    } else if (r < 0.95) {
                        // the next block: a spot 1.5 - 4 blocks away, from the floor to above the head
                        double a = Math.toRadians(hand.yaw + (rnd.nextDouble() - 0.5) * 80.0);
                        double dist = 1.5 + rnd.nextDouble() * 2.5;
                        queue.add(flick(spot(obsX - dist * Math.sin(a), GROUND - 0.5 + rnd.nextInt(4), obsZ + dist * Math.cos(a)), false));
                        if (!mining) {
                            swingTicks.add(tick + 2 + rnd.nextInt(4));
                            if (rnd.nextBoolean()) {
                                swingTicks.add(tick + 7 + rnd.nextInt(4));
                            }
                        }
                        queue.add(rest(200 + rnd.nextInt(700)));
                    } else {
                        queue.add(rest(500 + rnd.nextInt(2500)));
                    }
                    break;
                }
                case FERMO:
                    queue.add(rest(10_000));
                    break;
                case SEGUE: {
                    if (r < 0.75) {
                        Aim a = on(friend);
                        queue.add(flick(a, false));
                        queue.add(pursue(a, 1500 + rnd.nextInt(4500)));
                    } else {
                        Other o = rnd.nextBoolean() ? pick(9.0) : null;
                        if (o != null && o != friend) {
                            glance(on(o), 0.5);
                        } else {
                            queue.add(flick(fixed(hand.yaw + (rnd.nextDouble() - 0.5) * 160.0, rnd.nextDouble() * 30.0 - 10.0), false));
                        }
                        queue.add(rest(200 + rnd.nextInt(600)));
                    }
                    break;
                }
                case DUELLO_A_VUOTO: {
                    if (r < 0.9) {
                        Aim a = on(friend);
                        queue.add(flick(a, false));
                        queue.add(pursue(a, 2000 + rnd.nextInt(6000)));
                    } else {
                        queue.add(rest(300 + rnd.nextInt(700)));
                    }
                    break;
                }
                default:
                    // the Aimbot user: the hand rests for a stretch (the click aims) and aims by itself for the next
                    if (abResting) {
                        queue.add(rest(Math.max(1, abStretch) * 50.0));
                    } else {
                        queue.add(pursue(on(friend), Math.max(1, abStretch) * 50.0));
                    }
                    break;
            }
        }

        private void lookAround() {
            double speed = (30.0 + rnd.nextDouble() * 120.0) * (rnd.nextBoolean() ? 1.0 : -1.0);
            queue.add(pan(speed, (rnd.nextDouble() - 0.5) * 20.0, 300 + rnd.nextInt(900)));
            queue.add(rest(300 + rnd.nextInt(1700)));
        }

        private void begin(Act a, double now) {
            a.start = now;
            a.fromYaw = hand.wantYaw;
            a.fromPitch = hand.wantPitch;
            if (a.kind == FLICK) {
                a.aim.at(tmp);
                double dy = wrap(tmp[0] - hand.wantYaw);
                double dp = tmp[1] - hand.wantPitch;
                double amp = Math.hypot(dy, dp);
                double sd = a.exact ? 0.15 : errRatio * amp + 0.25;
                dy += rnd.nextGaussian() * sd;
                dp += rnd.nextGaussian() * sd * 0.6;
                a.toYaw = a.fromYaw + dy;
                a.toPitch = Math.max(-89.0, Math.min(89.0, a.fromPitch + dp));
                a.ms = Math.max(55.0, Math.min(700.0, (flickA + flickB * Math.sqrt(amp)) * Math.exp(rnd.nextGaussian() * 0.15)));
            } else if (a.kind == PURSUE) {
                a.aim.at(tmp);
                lastDelYaw = tmp[0];
                lastDelPitch = tmp[1];
                velYaw = 0.0;
                velPitch = 0.0;
            }
        }

        /** One millisecond of the hand. */
        private void advance(double now) {
            while (act == null || now >= act.start + act.ms) {
                Act next = queue.poll();
                if (next == null) {
                    script();
                    next = queue.poll();
                }
                begin(next, now);
                act = next;
            }
            switch (act.kind) {
                case FLICK: {
                    double t = Math.min(1.0, (now + 1.0 - act.start) / act.ms);
                    double s = t * t * t * (10.0 - 15.0 * t + 6.0 * t * t);
                    hand.wantYaw = act.fromYaw + (act.toYaw - act.fromYaw) * s;
                    hand.wantPitch = act.fromPitch + (act.toPitch - act.fromPitch) * s;
                    break;
                }
                case PAN: {
                    double ramp = Math.max(0.0, Math.min(1.0, Math.min(now - act.start, act.start + act.ms - now) / 150.0));
                    hand.wantYaw += act.panYaw * ramp / 1000.0;
                    hand.wantPitch = Math.max(-89.0, Math.min(89.0, hand.wantPitch + act.panPitch * ramp / 1000.0));
                    break;
                }
                case PURSUE: {
                    act.aim.at(tmp);
                    int i = (int) now & 511;
                    bufYaw[i] = tmp[0];
                    bufPitch[i] = tmp[1];
                    // the eye is late: the hand follows what was there a moment ago
                    int j = (int) (now - Math.min(delay, now - act.start)) & 511;
                    double aYaw = bufYaw[j];
                    double aPitch = bufPitch[j];
                    velYaw += (wrap(aYaw - lastDelYaw) * 1000.0 - velYaw) / 80.0;
                    velPitch += ((aPitch - lastDelPitch) * 1000.0 - velPitch) / 80.0;
                    lastDelYaw = aYaw;
                    lastDelPitch = aPitch;
                    double eYaw = wrap(aYaw - hand.wantYaw);
                    double ePitch = aPitch - hand.wantPitch;
                    noiseYaw += -noiseYaw / 60.0 + tremor * Math.sqrt(2.0 / 60.0) * rnd.nextGaussian();
                    noisePitch += -noisePitch / 60.0 + 0.6 * tremor * Math.sqrt(2.0 / 60.0) * rnd.nextGaussian();
                    hand.wantYaw += (feed * velYaw + gain * eYaw + noiseYaw) / 1000.0;
                    hand.wantPitch = Math.max(-89.0, Math.min(89.0,
                            hand.wantPitch + (feed * velPitch + gain * ePitch + noisePitch) / 1000.0));
                    if (Math.hypot(eYaw, ePitch) > catchUp && now - lastCatch > 300.0) {
                        // left behind: a flick to catch up, then the pursuit goes on
                        lastCatch = now;
                        double left = act.start + act.ms - now;
                        act.ms = now - act.start;
                        queue.addFirst(pursue(act.aim, left));
                        queue.addFirst(flick(act.aim, false));
                    }
                    break;
                }
                default:
                    break;
            }
        }

        // ---- the session ----

        Result run(int seconds) {
            Result result = new Result();
            Check.testSink = (check, info) -> {
                String cat = check.getCategory();
                if (cat.equals("Aim") || cat.equals("Combat")) {
                    result.flags.merge(check.getName(), 1, Integer::sum);
                }
            };
            StillSnapCheck.testJudged = () -> result.judged++;
            StillSnapCheck.testTrace = line -> {
                result.events++;
                if (TRACE) {
                    System.out.println("      " + scene + " tick " + tick + ": " + line.replaceAll("&[0-9a-f]", ""));
                }
            };
            if (FIXED) {
                FixedRangeCheck.testTrace = line -> System.out.println("      " + scene + " tick " + tick + ": "
                        + line.replaceAll("&[0-9a-f]", ""));
            }
            try {
                PlayerData d = new PlayerData(new UUID(0x84L, scene.ordinal()), "vicino");
                d.setEntityId(9);
                ClientEntityView view = d.getEntityView();
                long clock = 10_000_000L;
                Clock.set(clock);
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                d.handleMovement(GROUND, obsX, obsZ, true);
                d.handleRotation(new Vec2f(hand.yaw, hand.pitch));
                d.onTickEnd();
                float sentYaw = hand.yaw;
                float sentPitch = hand.pitch;
                int ticks = seconds * 20;
                for (tick = 0; tick < ticks; tick++) {
                    clock += 50L;
                    Clock.set(clock);
                    // what the client draws during this tick
                    world();
                    for (Other o : others) {
                        ClientEntityView.noteDimensions(o.id, 0.6, 1.8, clock, true, true);
                        view.benchShow(o.id, true, o.past[2][0], o.past[2][1], o.past[2][2],
                                o.past[3][0], o.past[3][1], o.past[3][2]);
                    }
                    // the clicks of the tick come before its movement, as in vanilla
                    boolean swing = mining || swingTicks.remove((Integer) tick);
                    if (clicking && tick >= nextClick) {
                        // 5 - 10 clicks per second in bursts, all in the air
                        swing = true;
                        nextClick = tick + (rnd.nextDouble() < 0.1 ? 10 + rnd.nextInt(30) : 2 + rnd.nextInt(3));
                    }
                    if (aimbot) {
                        swing = module();
                    }
                    observer();
                    for (int s = 0; s < 50; s++) {
                        frac = (s + 1) / 50.0;
                        double now = tick * 50.0 + s;
                        advance(now);
                        hand.frames(now + 1.0);
                    }
                    if (swing) {
                        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                    }
                    d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                    d.handleMovement(GROUND, obsX, obsZ, true);
                    if (hand.yaw != sentYaw || hand.pitch != sentPitch) {
                        sentYaw = hand.yaw;
                        sentPitch = hand.pitch;
                        d.handleRotation(new Vec2f(sentYaw, sentPitch));
                    }
                    d.onTickEnd();
                }
            } finally {
                Check.testSink = null;
                StillSnapCheck.testJudged = null;
                StillSnapCheck.testTrace = null;
                FixedRangeCheck.testTrace = null;
                for (Other o : others) {
                    ClientEntityView.DIMENSIONS.remove(o.id);
                }
            }
            return result;
        }

        /**
         * LiquidBounce's Aimbot at the tick start (Requires: Click, Linear), as in AuraSim: the click waits until the
         * crosshair is roughly on the target (or is made blind), the key stays down 1-2 ticks and while it is down
         * the module turns the REAL view toward the closest point of the hitbox. The target is beyond the reach, so
         * every click is a miss: only the arm swing goes out.
         *
         * @return true when this tick sends a swing
         */
        private boolean module() {
            Other foe = friend;
            if (--abStretch <= 0) {
                abResting = rnd.nextDouble() < abLazy;
                abStretch = abResting ? 6 + rnd.nextInt(20) : 10 + rnd.nextInt(40);
                queue.clear();
                act = null;
            }
            // what the client draws at the tick start, from the eyes of the last movement sent
            double sx = foe.past[3][0];
            double sy = foe.past[3][1];
            double sz = foe.past[3][2];
            double eyeY = GROUND + EYE;
            double beta = Math.toDegrees(Math.atan2(-(sx - obsX), sz - obsZ));
            double distT = Math.hypot(sx - obsX, sz - obsZ);
            if (abResting && Math.abs(wrap(beta - hand.yaw)) > 50.0) {
                // the target is about to leave the screen: the hand wakes up
                abResting = false;
                abStretch = 6 + rnd.nextInt(10);
                queue.clear();
                act = null;
            }
            boolean press = false;
            if (abClickAt < 0 && distT - 0.3 < 4.0 && tick - lastClickTick >= 2) {
                if (abRolledFor != lastClickTick) {
                    abRolledFor = lastClickTick;
                    abBlindNow = rnd.nextDouble() < abBlind;
                }
                double off = Math.abs(wrap(beta - hand.yaw)) - Math.toDegrees(Math.atan2(0.3, Math.max(0.3, distT)));
                if (abBlindNow || off <= abSloppy) {
                    abClickAt = tick + rnd.nextInt(3);
                }
            }
            if (abClickAt >= 0 && abClickAt <= tick) {
                abClickAt = -1;
                press = true;
                lastClickTick = tick;
                abHeld = 1 + rnd.nextInt(2);
            }
            if (abHeld > 0) {
                abHeld--;
                double[] box = {sx - 0.3, sy, sz - 0.3, sx + 0.3, sy + 1.8, sz + 0.3};
                double[] pt = AuraSim.nearestOnBox(obsX, eyeY, obsZ, box, rnd);
                double flat = Math.hypot(pt[0] - obsX, pt[2] - obsZ);
                if (Math.sqrt(flat * flat + (pt[1] - eyeY) * (pt[1] - eyeY)) <= 4.2) {
                    double toYaw = wrap(Math.toDegrees(Math.atan2(-(pt[0] - obsX), pt[2] - obsZ)) - hand.yaw);
                    double toPitch = Math.toDegrees(Math.atan2(-(pt[1] - eyeY), flat)) - hand.pitch;
                    double hSpeed = abLo + rnd.nextDouble() * (abHi - abLo);
                    double vSpeed = abLo + rnd.nextDouble() * (abHi - abLo);
                    hand.push(Math.round(Math.max(-hSpeed, Math.min(hSpeed, toYaw)) / hand.quantum),
                            Math.round(Math.max(-vSpeed, Math.min(vSpeed, toPitch)) / hand.quantum));
                }
            }
            return press;
        }
    }

    private static double wrap(double degrees) {
        double d = degrees % 360.0;
        if (d > 180.0) {
            d -= 360.0;
        } else if (d <= -180.0) {
            d += 360.0;
        }
        return d;
    }

    static Result run(Scene scene, long seed, int seconds) {
        return new Sim(scene, seed).run(seconds);
    }

    private static String yaml(double engage) {
        StringBuilder sb = new StringBuilder("checks:\n  stillsnap:\n    engageDistance: ").append(engage).append('\n');
        for (String pair : System.getProperty("near.extra", "").split(",")) {
            String[] kv = pair.split("=");
            if (kv.length == 2) {
                sb.append("    ").append(kv[0].trim()).append(": ").append(kv[1].trim()).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * Every scene with the engagement at 6 and 8 blocks (the cheat scenes also at 0, as before engageDistance).
     *
     * @return how many things went wrong: a human with a flag on one of the checks that use the engagement
     */
    public static int verify(int seeds, int seconds) {
        int failures = 0;
        System.out.println("\nNEAR - close to other players without ever hitting: " + seeds
                + " sessions of " + seconds + " s per scene");
        try {
            for (double engage : new double[]{0.0, 6.0, 8.0}) {
                Traccia.loadSettings(yaml(engage));
                System.out.println(engage == 0.0 ? "engagement off (as before engageDistance), cheats only:"
                        : "engagement at " + (int) engage + " blocks:");
                for (Scene scene : Scene.values()) {
                    if (engage == 0.0 && scene.human) {
                        continue;
                    }
                    int flagged = 0;
                    long judged = 0;
                    long events = 0;
                    Map<String, Integer> sessions = new TreeMap<>();
                    for (int s = 0; s < seeds; s++) {
                        Result r = run(scene, s, seconds);
                        judged += r.judged;
                        events += r.events;
                        flagged += r.flags.containsKey("stillsnap") ? 1 : 0;
                        for (String name : r.flags.keySet()) {
                            if (!name.equals("stillsnap")) {
                                sessions.merge(name, 1, Integer::sum);
                            }
                        }
                    }
                    System.out.printf("  %-15s stillsnap %2d/%d sessions, %7d ticks judged, %4d snaps from still"
                                    + " (%.2f per 1000)%s  [%s]%n", scene, flagged, seeds, judged, events,
                            judged == 0 ? 0.0 : events * 1000.0 / judged,
                            sessions.isEmpty() ? "" : ", other checks (sessions): " + sessions, scene.label);
                    if (scene.human) {
                        sessions.put("stillsnap", flagged);
                        for (String name : ENGAGED) {
                            if (sessions.getOrDefault(name, 0) > 0) {
                                failures++;
                                System.out.println("  ERROR: " + scene + " is a human who does not fight, " + name
                                        + " flags it in " + sessions.get(name) + " sessions");
                            }
                        }
                    }
                }
            }
        } finally {
            // back to the factory values for whoever runs after
            Traccia.loadSettings("checks: {}\n");
        }
        return failures;
    }

    public static void main(String[] args) {
        PeStub.install();
        int failures = verify(args.length > 0 ? Integer.parseInt(args[0]) : 12,
                args.length > 1 ? Integer.parseInt(args[1]) : 120);
        System.out.println(failures == 0 ? "\nNEAR: ALL OK" : "\nNEAR: " + failures + " ERRORS");
        System.exit(failures == 0 ? 0 : 1);
    }
}
