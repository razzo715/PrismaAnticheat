package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Bench for the baritone check (0.12).
 *
 * Baritone simulated as in its code (LookBehavior, AimProcessor,
 * RotationUtils, MovementHelper): walking toward the center of the next
 * block with a server-side-only rotation, the random yaw offset
 * redrawn every tick (randomLooking113 = 2), the pitch left as it is (and
 * "leveled" by one degree if outside -20..10), the rotations rounded to the
 * mouse quantum from the view (1.20+), digging and placement toward the
 * center of the block or of a face. Variants: without jitter, the old
 * version (no quantum), the player moving the view while the bot
 * walks, walking only.
 *
 * Against: simulated humans who explore, dig tunnels (aim with error,
 * click held down or after aiming), build, plus the worst cases
 * of each signal: horizontal-only mouse, mouse shaken right and
 * left, trembling hand, walking straight from the center of a block with the
 * exact yaw of a teleport.
 *
 * Baritone #mine as in the recording of 22/11 (the pitch at about one degree per tick,
 * each step rounded to the quantum, the yaw jumping to the next block and then jittering), against a controller
 * through Steam Input (a stick held still repeats the same count), a mouse shaken while it drags the pitch, the
 * spyglass, a sensitivity change, pillaring at pitch 90. The "traccia" mode replays real recordings through the
 * baritone check only, with the time of each flag, so the parts of a session can be told apart.
 *
 *   ./gradlew bancoBaritone                          30 sessions of 180 s per profile
 *   ./gradlew bancoBaritone --args="60 600 legacy"   client without tick end (via ViaVersion)
 *   ./gradlew bancoBaritone --args="info BARITONE 60 B"   debug lines of one session
 *   ./gradlew bancoBaritone --args="200 1800 BARITONE_MINE121 HUMAN_CONTROLLER"   only those profiles
 *   ./gradlew bancoBaritone --args="traccia C:\path\a.csv C:\path\records"   real recordings
 */
public final class BaritoneSim {

    enum Profile {
        BARITONE("Baritone 1.20+ default (#mine, #goto)", true),
        BARITONE_WALK("Baritone walking only (#goto)", true),
        BARITONE_NOJITTER("Baritone, randomLooking113 = 0", true),
        BARITONE_NOJITTER_WALK("Baritone, randomLooking113 = 0, walking only", true),
        BARITONE_OLD("old Baritone (1.12-1.19, no quantum)", true),
        BARITONE_LOOKAROUND("Baritone, the player turns the view", true),
        HUMAN_EXPLORER("human exploring", false),
        HUMAN_MINER("human digging tunnels", false),
        HUMAN_BUILDER("human building", false),
        HUMAN_PANNER("human, horizontal-only mouse", false),
        HUMAN_WIGGLER("human shaking the mouse (5% vertical)", false),
        HUMAN_TREMOR("human with a trembling hand", false),
        HUMAN_CENTERLINE("human from the center of a block, exact yaw", false),
        HUMAN_WIGGLER_PURE("limit case: shakes at 3-7 Hz, 0 vertical", false),
        // at the end so that the seeds of the profiles above stay the same
        BARITONE_MINE121("Baritone #mine as recorded (pitch 1/tick)", true),
        HUMAN_CONTROLLER("human with a controller (Steam Input)", false),
        HUMAN_SHAKEDRAG("human: shakes and drags the pitch", false),
        HUMAN_SHAKEDRAG_STEADY("limit case: steady dragged pitch", false),
        HUMAN_ZOOM("human with the spyglass (quantum / 8)", false),
        HUMAN_SENSCHANGE("human changing the sensitivity", false),
        HUMAN_PILLAR("human pillaring (pitch 90)", false);

        final String label;
        final boolean cheat;

        Profile(String label, boolean cheat) {
            this.label = label;
            this.cheat = cheat;
        }
    }

    static final class Result {
        int violations;
        int firstFlagTick = -1;
        final Map<Character, Integer> byType = new TreeMap<>();
        // raw rates from the debug lines: A blocks (exact), B windows
        // (suspicious), C rotations while walking (exact)
        int aEvents;
        int aExact;
        int bWindows;
        int bSuspicious;
        int cSamples;
        int cExact;
        // D runs (equal pitch steps) and those with a computed yaw
        int dRuns;
        int dComputed;

        void add(Result o) {
            violations += o.violations;
            o.byType.forEach((k, v) -> byType.merge(k, v, Integer::sum));
            aEvents += o.aEvents;
            aExact += o.aExact;
            bWindows += o.bWindows;
            bSuspicious += o.bSuspicious;
            cSamples += o.cSamples;
            cExact += o.cExact;
            dRuns += o.dRuns;
            dComputed += o.dComputed;
        }

        void trace(String line) {
            if (showD && (line.contains("baritone D") || line.contains("FLAG D"))
                    && (line.contains("calcolato") || line.contains("computed") || line.contains(" D punteggio")
                    || line.contains(" D score"))) {
                System.out.println("    " + line.replaceAll("&[0-9a-fk-or]", ""));
            }
            if (line.contains("baritone A ") && line.contains(" pitch ")) {
                aEvents++;
                if (line.contains("esatto")) {
                    aExact++;
                }
            } else if (line.contains("baritone B pitch")) {
                bWindows++;
                if (line.contains("tremolio")) {
                    bSuspicious++;
                }
            } else if (line.contains("baritone C yaw")) {
                String[] parts = line.substring(line.lastIndexOf(' ') + 1).split("/");
                cExact += Integer.parseInt(parts[0]);
                cSamples += Integer.parseInt(parts[1]);
            } else if (line.contains("baritone D pitch")) {
                dRuns++;
                if (line.contains("calcolato") || line.contains("computed")) {
                    dComputed++;
                }
            }
        }
    }

    // =====================================================================
    //  session: a client that sends packets to a PlayerData
    // =====================================================================

    /** Client without tick end (older than 1.21.2, via ViaVersion). */
    static volatile boolean legacy;

    /** print the D runs with a computed yaw and the D score ("mostraD" after the numbers). */
    static volatile boolean showD;

    static final class Session {
        final Random r;
        final PlayerData data;
        final Result result = new Result();
        double slider;
        double mouseFactor;
        final double y = 64.0;
        double x;
        double z;
        double vx;
        double vz;
        /** client view (for humans it is also the rotation sent) */
        float camYaw;
        float camPitch;
        double carryYaw;
        double carryPitch;
        private double lastX = Double.NaN;
        private double lastZ = Double.NaN;
        private float lastYaw = Float.NaN;
        private float lastPitch = Float.NaN;
        int tick;

        Session(long seed) {
            r = new Random(seed);
            data = new PlayerData(new UUID(0x7AL, seed), "sim");
            data.setEntityId(7);
            MovementContext c = data.getContext();
            c.attributesKnown = true;
            c.attrBlockRange = 4.5;
            // one player in three keeps the default 100%, the others do not
            slider = r.nextDouble() < 0.33 ? 0.5 : (10 + r.nextInt(123)) / 142.0;
            double f = slider * (double) 0.6f + (double) 0.2f;
            mouseFactor = f * f * f * 8.0;
            x = 0.5 + r.nextDouble() * 0.2 - 0.1;
            z = 0.5 + r.nextDouble() * 0.2 - 0.1;
            camYaw = (float) (r.nextDouble() * 360.0 - 180.0);
            camPitch = (float) (r.nextGaussian() * 12.0 + 8.0);
            Check.testSink = (check, info) -> {
                if (!check.getName().equals("baritone")) {
                    return;
                }
                result.violations++;
                if (result.firstFlagTick < 0) {
                    result.firstFlagTick = tick;
                }
                result.byType.merge(info.charAt(0), 1, Integer::sum);
            };
        }

        double quantum() {
            return (float) mouseFactor * 0.15f;
        }

        /** a new slider value, or the spyglass (the factor without its 8), as the client does. */
        void setMouse(double newSlider, boolean scoping) {
            slider = newSlider;
            double f = slider * (double) 0.6f + (double) 0.2f;
            mouseFactor = f * f * f * (scoping ? 1.0 : 8.0);
            carryYaw = 0.0;
            carryPitch = 0.0;
        }

        /** Mouse counts on the view, like Entity#turn. */
        void turn(long countsYaw, long countsPitch) {
            camYaw += (float) (countsYaw * mouseFactor) * 0.15f;
            camPitch = clampPitch(camPitch + (float) (countsPitch * mouseFactor) * 0.15f);
        }

        /** An intended movement (degrees) becomes integer counts; the remainder stays in the sensor. */
        void mouse(double degYaw, double degPitch) {
            double q = mouseFactor * 0.15;
            double cy = degYaw / q + carryYaw;
            double cp = degPitch / q + carryPitch;
            long ny = Math.round(cy);
            long np = Math.round(cp);
            carryYaw = cy - ny;
            carryPitch = cp - np;
            turn(ny, np);
        }

        /** Simplified ground physics: friction 0.546, push 0.13 (sprint) or 0.1. */
        void physics(float moveYaw, boolean forward, double accel) {
            vx *= 0.546;
            vz *= 0.546;
            if (forward) {
                double rad = Math.toRadians(moveYaw);
                vx += -Math.sin(rad) * accel;
                vz += Math.cos(rad) * accel;
            }
            if (Math.abs(vx) < 0.003) {
                vx = 0.0;
            }
            if (Math.abs(vz) < 0.003) {
                vz = 0.0;
            }
            x += vx;
            z += vz;
        }

        /** The tick's packet (if there is something to send) and the tick end. */
        void send(float yaw, float pitch) {
            boolean moved = x != lastX || z != lastZ;
            boolean rotated = yaw != lastYaw || pitch != lastPitch;
            if (moved || rotated) {
                data.countMovePacket();
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                if (moved) {
                    data.handleMovement(y, x, z, true);
                }
                if (rotated) {
                    data.handleRotation(new Vec2f(yaw, pitch));
                }
            }
            lastX = x;
            lastZ = z;
            lastYaw = yaw;
            lastPitch = pitch;
            if (!legacy) {
                data.onTickEnd();
            }
            tick++;
            Clock.set(Clock.millis() + 50L);
        }

        double eyeY(boolean sneaking) {
            return y + (sneaking ? 1.27 : 1.62);
        }
    }

    // =====================================================================
    //  geometry
    // =====================================================================

    static float clampPitch(float pitch) {
        return Math.max(-90.0f, Math.min(90.0f, pitch));
    }

    static double wrap(double d) {
        d %= 360.0;
        if (d >= 180.0) {
            d -= 360.0;
        } else if (d < -180.0) {
            d += 360.0;
        }
        return d;
    }

    /** Rotation from the eye to the point, with the yaw close to the current one (like Baritone). */
    static float[] lookAt(double ex, double ey, double ez, double px, double py, double pz, float current) {
        double dx = px - ex;
        double dy = py - ey;
        double dz = pz - ez;
        double h = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) Math.toDegrees(Math.atan2(-dy, h));
        yaw = current + (float) wrap(yaw - current);
        return new float[]{yaw, pitch};
    }

    /** Baritone's AimProcessor#calculateMouseMove: the movement rounded to the quantum. */
    static float mouseMove(float current, float target, double slider) {
        double f = slider * (double) 0.6f + (double) 0.2f;
        float minAngle = (float) (f * f * f * 8.0d) * 0.15f;
        long px = Math.round((target - current) / minAngle);
        return current + (float) (px * f * f * f * 8.0d) * 0.15f;
    }

    static boolean rayHits(double ox, double oy, double oz, float yaw, float pitch, double reach,
                           double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        double yawRad = Math.toRadians(yaw);
        double pitchRad = Math.toRadians(pitch);
        double[] d = {-Math.sin(yawRad) * Math.cos(pitchRad), -Math.sin(pitchRad), Math.cos(yawRad) * Math.cos(pitchRad)};
        double[] o = {ox, oy, oz};
        double[] lo = {minX, minY, minZ};
        double[] hi = {maxX, maxY, maxZ};
        double tMin = 0.0;
        double tMax = reach;
        for (int a = 0; a < 3; a++) {
            if (Math.abs(d[a]) < 1.0e-12) {
                if (o[a] < lo[a] || o[a] > hi[a]) {
                    return false;
                }
                continue;
            }
            double t1 = (lo[a] - o[a]) / d[a];
            double t2 = (hi[a] - o[a]) / d[a];
            if (t1 > t2) {
                double t = t1;
                t1 = t2;
                t2 = t;
            }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMin > tMax) {
                return false;
            }
        }
        return true;
    }

    static boolean looksAtBlock(Session s, float yaw, float pitch, boolean sneaking, int bx, int by, int bz) {
        return rayHits(s.x, s.eyeY(sneaking), s.z, yaw, pitch, 4.5, bx, by, bz, bx + 1, by + 1, bz + 1);
    }

    // =====================================================================
    //  Baritone
    // =====================================================================

    private static final int[][] STEPS = {
            {0, 1}, {0, -1}, {1, 0}, {-1, 0}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}
    };

    static void runBaritone(Session s, Profile p, int ticks) {
        boolean old = p == Profile.BARITONE_OLD;
        double look113 = p == Profile.BARITONE_NOJITTER || p == Profile.BARITONE_NOJITTER_WALK ? 0.0 : 2.0;
        boolean walkOnly = p == Profile.BARITONE_WALK || p == Profile.BARITONE_NOJITTER_WALK;
        boolean lookAround = p == Profile.BARITONE_LOOKAROUND;
        Random r = s.r;

        int[] step = STEPS[r.nextInt(4)];
        int destX = (int) Math.floor(s.x) + step[0];
        int destZ = (int) Math.floor(s.z) + step[1];
        // activity: 0 walks, 1 digs, 2 places
        int activity = 0;
        int[][] blocks = new int[3][];
        int blockIndex = 0;
        int blockCount = 0;
        int breakLeft = 0;
        int delay = 0;
        boolean digging = false;
        double[] placePoint = null;
        int placeFace = 1;
        HumanMouse camera = new HumanMouse(s, 0.25);

        while (s.tick < ticks) {
            // AimProcessor#tick: new offsets every tick
            double offYaw = (r.nextDouble() - 0.5) * 0.01;
            double offPitch = (r.nextDouble() - 0.5) * 0.01;
            double rand = r.nextDouble() - 0.5;
            if (Math.abs(rand) < 0.1) {
                rand *= 4.0;
            }
            offYaw += rand * look113;

            if (activity == 0) {
                if (lookAround) {
                    camera.tickExplorer(false);
                }
                // walking: yaw toward the center of the destination, pitch as it is
                float[] target = lookAt(s.x, s.eyeY(false), s.z, destX + 0.5, s.y + 0.5, destZ + 0.5, s.camYaw);
                float sendYaw;
                float sendPitch;
                if (old) {
                    sendYaw = target[0] + (float) offYaw;
                    sendPitch = s.camPitch;
                } else {
                    float desiredPitch = s.camPitch;
                    if (desiredPitch < -20.0f) {
                        desiredPitch += 1.0f;
                    } else if (desiredPitch > 10.0f) {
                        desiredPitch -= 1.0f;
                    }
                    sendYaw = mouseMove(s.camYaw, target[0] + (float) offYaw, s.slider);
                    sendPitch = clampPitch(mouseMove(s.camPitch, desiredPitch + (float) offPitch, s.slider));
                }
                s.physics(sendYaw, true, 0.13);
                s.send(sendYaw, sendPitch);
                if ((int) Math.floor(s.x) == destX && (int) Math.floor(s.z) == destZ) {
                    // movement finished: the next one
                    if (r.nextDouble() > 0.6) {
                        int[] next;
                        do {
                            next = STEPS[r.nextInt(STEPS.length)];
                        } while (next[0] == -step[0] && next[1] == -step[1]);
                        step = next;
                    }
                    destX += step[0];
                    destZ += step[1];
                    double roll = r.nextDouble();
                    if (!walkOnly && roll < 0.22) {
                        activity = 1;
                        blockCount = 1 + r.nextInt(2);
                        blocks[0] = new int[]{destX, 65, destZ};
                        blocks[1] = new int[]{destX, 64, destZ};
                        blockIndex = 0;
                        breakLeft = 0;
                        digging = false;
                        delay = 0;
                    } else if (!walkOnly && roll < 0.27) {
                        activity = 2;
                        blockCount = 1 + r.nextInt(3);
                        blockIndex = 0;
                        placePoint = null;
                    }
                }
                continue;
            }

            if (activity == 1) {
                // digging (client view): points at the center of the block
                int[] b = blocks[blockIndex];
                if (digging) {
                    breakLeft--;
                    if (breakLeft <= 0) {
                        digging = false;
                        blockIndex++;
                        delay = 5;
                        if (blockIndex >= blockCount) {
                            activity = 0;
                            continue;
                        }
                        b = blocks[blockIndex];
                    }
                } else if (delay > 0) {
                    delay--;
                } else if (looksAtBlock(s, s.camYaw, s.camPitch, false, b[0], b[1], b[2])) {
                    // the click goes out with the rotation from the start of the tick, before the movement
                    s.data.getBaritoneCheck().onDigStart(b[0], b[1], b[2], 2);
                    digging = true;
                    breakLeft = 4 + r.nextInt(14);
                }
                float[] target = lookAt(s.x, s.eyeY(false), s.z, b[0] + 0.5, b[1] + 0.5, b[2] + 0.5, s.camYaw);
                if (old) {
                    s.camYaw = target[0] + (float) offPitch;
                    s.camPitch = clampPitch(target[1] + (float) ((r.nextDouble() - 0.5) * 0.01));
                } else {
                    s.camYaw = mouseMove(s.camYaw, target[0] + (float) offYaw, s.slider);
                    s.camPitch = clampPitch(mouseMove(s.camPitch, target[1] + (float) offPitch, s.slider));
                }
                s.physics(s.camYaw, false, 0.0);
                s.send(s.camYaw, s.camPitch);
                continue;
            }

            // placement: on top of a ground block 2-3 blocks away, toward the
            // point at 1/4 (attemptToPlaceABlock) or the center of the face above
            if (placePoint == null) {
                double angle = r.nextDouble() * Math.PI * 2.0;
                double dist = 2.0 + r.nextDouble();
                int ax = (int) Math.floor(s.x + Math.cos(angle) * dist);
                int az = (int) Math.floor(s.z + Math.sin(angle) * dist);
                blocks[2] = new int[]{ax, 63, az};
                placeFace = 1;
                placePoint = r.nextDouble() < 0.7
                        ? new double[]{ax + 0.5, 63.75, az + 0.5}
                        : new double[]{ax + 0.5, 64.0, az + 0.5};
                delay = 0;
            }
            int[] against = blocks[2];
            if (delay > 0) {
                delay--;
            } else if (looksAtBlock(s, s.camYaw, s.camPitch, false, against[0], against[1], against[2])) {
                s.data.getBaritoneCheck().onBlockClick(against[0], against[1], against[2], placeFace);
                blockIndex++;
                placePoint = null;
                delay = 4;
                if (blockIndex >= blockCount) {
                    activity = 0;
                }
            }
            if (placePoint != null) {
                float[] target = lookAt(s.x, s.eyeY(false), s.z, placePoint[0], placePoint[1], placePoint[2], s.camYaw);
                if (old) {
                    s.camYaw = target[0] + (float) offPitch;
                    s.camPitch = clampPitch(target[1] + (float) ((r.nextDouble() - 0.5) * 0.01));
                } else {
                    s.camYaw = mouseMove(s.camYaw, target[0] + (float) offYaw, s.slider);
                    s.camPitch = clampPitch(mouseMove(s.camPitch, target[1] + (float) offPitch, s.slider));
                }
            }
            s.physics(s.camYaw, false, 0.0);
            s.send(s.camYaw, s.camPitch);
        }
    }

    // =====================================================================
    //  humans
    // =====================================================================

    /** The mouse of a human looking around: still, smooth pans, quick glances. */
    static final class HumanMouse {
        final Session s;
        final double stillShare;
        int mode;
        int left;
        double vYaw;
        double vPitch;
        double wantYaw;
        double wantPitch;
        float flickYaw;
        float flickPitch;
        double gain;

        HumanMouse(Session s, double stillShare) {
            this.s = s;
            this.stillShare = stillShare;
        }

        void tickExplorer(boolean horizontalOnly) {
            Random r = s.r;
            if (--left <= 0) {
                double roll = r.nextDouble();
                mode = roll < stillShare ? 0 : roll < 0.85 ? 1 : 2;
                left = 20 + r.nextInt(60);
                wantYaw = r.nextGaussian() * 1.6;
                wantPitch = horizontalOnly ? 0.0 : r.nextGaussian() * 0.4;
                if (mode == 2) {
                    left = 6 + r.nextInt(6);
                    flickYaw = s.camYaw + (float) (r.nextGaussian() * 70.0);
                    flickPitch = clampPitch((float) (r.nextGaussian() * 15.0 + 10.0));
                    gain = 0.3 + r.nextDouble() * 0.3;
                }
            }
            switch (mode) {
                case 0:
                    if (r.nextDouble() < 0.04) {
                        s.turn(r.nextBoolean() ? 1 : -1, horizontalOnly ? 0 : (r.nextDouble() < 0.5 ? 1 : 0));
                    }
                    break;
                case 1:
                    vYaw = vYaw * 0.8 + wantYaw * 0.2 + r.nextGaussian() * 0.15;
                    vPitch = horizontalOnly ? 0.0 : vPitch * 0.8 + wantPitch * 0.2 + r.nextGaussian() * 0.06;
                    s.mouse(vYaw, vPitch);
                    break;
                default:
                    double ey = wrap(flickYaw - s.camYaw);
                    double ep = horizontalOnly ? 0.0 : flickPitch - s.camPitch;
                    s.mouse(ey * gain + r.nextGaussian() * (0.04 * Math.abs(ey) + 0.05),
                            horizontalOnly ? 0.0 : ep * gain + r.nextGaussian() * (0.04 * Math.abs(ep) + 0.05));
                    break;
            }
        }
    }

    static void runExplorer(Session s, int ticks, boolean horizontalOnly) {
        HumanMouse mouse = new HumanMouse(s, 0.35);
        boolean walking = true;
        int walkLeft = 40;
        while (s.tick < ticks) {
            if (--walkLeft <= 0) {
                walking = s.r.nextDouble() < 0.8;
                walkLeft = 20 + s.r.nextInt(120);
            }
            mouse.tickExplorer(horizontalOnly);
            s.physics(s.camYaw, walking, 0.13);
            s.send(s.camYaw, s.camPitch);
        }
    }

    /** A human's aim toward (ty, tp): a proportional step with noise. */
    static void humanAim(Session s, float ty, float tp, double gain) {
        double ey = wrap(ty - s.camYaw);
        double ep = tp - s.camPitch;
        s.mouse(ey * gain + s.r.nextGaussian() * (0.05 * Math.abs(ey) + 0.04),
                ep * gain + s.r.nextGaussian() * (0.05 * Math.abs(ep) + 0.04));
    }

    /** A random point on a face: the center plus the hand's error, inside the face. */
    static double[] facePoint(Random r, int bx, int by, int bz, int face, double sd) {
        double u = Math.max(0.03, Math.min(0.97, 0.5 + r.nextGaussian() * sd));
        double v = Math.max(0.03, Math.min(0.97, 0.5 + r.nextGaussian() * sd));
        switch (face) {
            case 1: return new double[]{bx + u, by + 1.0, bz + v};
            case 2: return new double[]{bx + u, by + v, bz};
            case 3: return new double[]{bx + u, by + v, bz + 1.0};
            case 4: return new double[]{bx, by + v, bz + u};
            case 5: return new double[]{bx + 1.0, by + v, bz + u};
            default: return new double[]{bx + u, by, bz + v};
        }
    }

    static void runMiner(Session s, int ticks) {
        Random r = s.r;
        double sd = 0.08 + r.nextDouble() * 0.17;
        boolean holdClick = r.nextBoolean();
        int[] dir = STEPS[r.nextInt(4)];
        int face = dir[0] == 1 ? 4 : dir[0] == -1 ? 5 : dir[1] == 1 ? 2 : 3;
        // the tunnel: the player stands at the center of the block (0,0), digs ahead
        s.camYaw = (float) Math.toDegrees(Math.atan2(-dir[0], dir[1])) + (float) (r.nextGaussian() * 5.0);
        while (s.tick < ticks) {
            int fx = (int) Math.floor(s.x) + dir[0];
            int fz = (int) Math.floor(s.z) + dir[1];
            int[][] targets = {{fx, 65, fz}, {fx, 64, fz}};
            for (int[] b : targets) {
                double[] point = facePoint(r, b[0], b[1], b[2], face, sd);
                boolean started = false;
                int settle = 0;
                int guard = 0;
                double gain = 0.35 + r.nextDouble() * 0.3;
                while (!started && s.tick < ticks && guard++ < 60) {
                    float[] target = lookAt(s.x, s.eyeY(false), s.z, point[0], point[1], point[2], s.camYaw);
                    double err = Math.hypot(wrap(target[0] - s.camYaw), target[1] - s.camPitch);
                    if (err > 0.6) {
                        humanAim(s, target[0], target[1], gain);
                    } else {
                        settle++;
                    }
                    boolean on = looksAtBlock(s, s.camYaw, s.camPitch, false, b[0], b[1], b[2]);
                    if (on && (holdClick || settle >= 1 + r.nextInt(3))) {
                        s.data.getBaritoneCheck().onDigStart(b[0], b[1], b[2], face);
                        started = true;
                    }
                    s.physics(s.camYaw, false, 0.0);
                    s.send(s.camYaw, s.camPitch);
                }
                int hold = 4 + r.nextInt(14);
                for (int i = 0; i < hold && s.tick < ticks; i++) {
                    if (r.nextDouble() < 0.25) {
                        s.turn(r.nextInt(3) - 1, r.nextInt(3) - 1);
                    }
                    s.physics(s.camYaw, false, 0.0);
                    s.send(s.camYaw, s.camPitch);
                }
                for (int i = 0; i < 4 + r.nextInt(6) && s.tick < ticks; i++) {
                    s.physics(s.camYaw, false, 0.0);
                    s.send(s.camYaw, s.camPitch);
                }
            }
            // forward by one block, correcting the aim toward the tunnel
            float ahead = (float) Math.toDegrees(Math.atan2(-dir[0], dir[1]));
            int guard = 0;
            int tx = (int) Math.floor(s.x) + dir[0];
            int tz = (int) Math.floor(s.z) + dir[1];
            while (s.tick < ticks && guard++ < 30
                    && ((int) Math.floor(s.x) != tx || (int) Math.floor(s.z) != tz)) {
                humanAim(s, ahead + (float) (r.nextGaussian() * 2.0), (float) (10.0 + r.nextGaussian() * 5.0), 0.3);
                s.physics(s.camYaw, true, 0.1);
                s.send(s.camYaw, s.camPitch);
            }
            for (int i = 0; i < 3 && s.tick < ticks; i++) {
                s.physics(s.camYaw, false, 0.0);
                s.send(s.camYaw, s.camPitch);
            }
            if (r.nextDouble() < 0.1) {
                // every so often the tunnel turns
                dir = STEPS[r.nextInt(4)];
                face = dir[0] == 1 ? 4 : dir[0] == -1 ? 5 : dir[1] == 1 ? 2 : 3;
            }
        }
    }

    static void runBuilder(Session s, int ticks) {
        Random r = s.r;
        double sd = 0.1 + r.nextDouble() * 0.15;
        HumanMouse mouse = new HumanMouse(s, 0.5);
        while (s.tick < ticks) {
            // a few blocks on the ground ahead, then two steps
            int count = 2 + r.nextInt(6);
            for (int k = 0; k < count && s.tick < ticks; k++) {
                double angle = Math.toRadians(s.camYaw) + r.nextGaussian() * 0.6;
                double dist = 1.6 + r.nextDouble() * 1.8;
                int ax = (int) Math.floor(s.x - Math.sin(angle) * dist);
                int az = (int) Math.floor(s.z + Math.cos(angle) * dist);
                if (ax == (int) Math.floor(s.x) && az == (int) Math.floor(s.z)) {
                    continue;
                }
                double[] point = facePoint(r, ax, 63, az, 1, sd);
                double gain = 0.35 + r.nextDouble() * 0.3;
                int settle = 0;
                int guard = 0;
                boolean done = false;
                while (!done && s.tick < ticks && guard++ < 60) {
                    float[] target = lookAt(s.x, s.eyeY(false), s.z, point[0], point[1], point[2], s.camYaw);
                    double err = Math.hypot(wrap(target[0] - s.camYaw), target[1] - s.camPitch);
                    if (err > 0.6) {
                        humanAim(s, target[0], target[1], gain);
                    } else {
                        settle++;
                    }
                    if (settle >= 1 + r.nextInt(3) && looksAtBlock(s, s.camYaw, s.camPitch, false, ax, 63, az)) {
                        s.data.getBaritoneCheck().onBlockClick(ax, 63, az, 1);
                        done = true;
                    }
                    s.physics(s.camYaw, false, 0.0);
                    s.send(s.camYaw, s.camPitch);
                }
            }
            for (int i = 0; i < 20 + r.nextInt(40) && s.tick < ticks; i++) {
                mouse.tickExplorer(false);
                s.physics(s.camYaw, i < 10, 0.1);
                s.send(s.camYaw, s.camPitch);
            }
        }
    }

    /** Shakes right and left at 3-7 Hz, in bursts, with a bit of vertical movement (or none). */
    static void runWiggler(Session s, int ticks, double vertical) {
        Random r = s.r;
        HumanMouse mouse = new HumanMouse(s, 0.4);
        while (s.tick < ticks) {
            int calm = 60 + r.nextInt(140);
            for (int i = 0; i < calm && s.tick < ticks; i++) {
                mouse.tickExplorer(false);
                s.physics(s.camYaw, true, 0.13);
                s.send(s.camYaw, s.camPitch);
            }
            double hz = 3.0 + r.nextDouble() * 4.0;
            double amplitude = 0.5 + r.nextDouble() * 2.5;
            double phase = r.nextDouble() * Math.PI * 2.0;
            int burst = 20 + r.nextInt(60);
            double before = 0.0;
            for (int i = 1; i <= burst && s.tick < ticks; i++) {
                double level = amplitude * Math.sin(2.0 * Math.PI * hz * i / 20.0 + phase)
                        * (1.0 + r.nextGaussian() * 0.15);
                double delta = level - before;
                before = level;
                s.mouse(delta, delta * vertical * r.nextGaussian());
                s.physics(s.camYaw, true, 0.13);
                s.send(s.camYaw, s.camPitch);
            }
        }
    }

    /** The hand trembling around a point (on both axes), while walking. */
    static void runTremor(Session s, int ticks) {
        Random r = s.r;
        double counts = 0.8 + r.nextDouble() * 1.4;
        HumanMouse mouse = new HumanMouse(s, 0.6);
        double lastYaw = 0.0;
        double lastPitch = 0.0;
        while (s.tick < ticks) {
            double oy = r.nextGaussian() * counts;
            double op = r.nextGaussian() * counts;
            s.turn(Math.round(oy - lastYaw), Math.round(op - lastPitch));
            lastYaw = Math.round(oy);
            lastPitch = Math.round(op);
            if (r.nextDouble() < 0.3) {
                mouse.tickExplorer(false);
            }
            s.physics(s.camYaw, true, 0.13);
            s.send(s.camYaw, s.camPitch);
        }
    }

    /** Teleported to the center of a block with an exact yaw of -90: walks straight, small corrections. */
    static void runCenterline(Session s, int ticks) {
        Random r = s.r;
        s.x = 0.5;
        s.z = 0.5;
        s.camYaw = -90.0f;
        s.camPitch = 0.0f;
        long offset = 0;
        int next = 20 + r.nextInt(40);
        while (s.tick < ticks) {
            if (--next <= 0) {
                if (offset != 0 && r.nextDouble() < 0.6) {
                    // goes back exactly where it was
                    s.turn(-offset, r.nextDouble() < 0.3 ? (r.nextBoolean() ? 1 : -1) : 0);
                    offset = 0;
                } else {
                    long c = (r.nextInt(3) + 1) * (r.nextBoolean() ? 1 : -1);
                    s.turn(c, r.nextDouble() < 0.3 ? (r.nextBoolean() ? 1 : -1) : 0);
                    offset += c;
                }
                next = 5 + r.nextInt(50);
            }
            s.physics(s.camYaw, true, 0.13);
            s.send(s.camYaw, s.camPitch);
        }
    }

    // =====================================================================
    //  Baritone #mine as recorded, and the humans at risk for D
    // =====================================================================

    /** The random yaw offset of the tick (randomLooking113), redrawn every tick as in runBaritone. */
    static double yawJitter(Random r, double look113) {
        double off = (r.nextDouble() - 0.5) * 0.01;
        double rand = r.nextDouble() - 0.5;
        if (Math.abs(rand) < 0.1) {
            rand *= 4.0;
        }
        return off + rand * look113;
    }

    /** The face of the block turned toward the eye (0 down, 1 up, 2 north, 3 south, 4 west, 5 east). */
    static int facingFace(double ex, double ey, double ez, int bx, int by, int bz) {
        double dx = bx + 0.5 - ex;
        double dy = by + 0.5 - ey;
        double dz = bz + 0.5 - ez;
        if (Math.abs(dy) >= Math.abs(dx) && Math.abs(dy) >= Math.abs(dz)) {
            return dy < 0.0 ? 1 : 0;
        }
        if (Math.abs(dx) >= Math.abs(dz)) {
            return dx > 0.0 ? 4 : 5;
        }
        return dz > 0.0 ? 2 : 3;
    }

    /**
     * Baritone #mine as the recording of 22/11 shows it (read only, not in the repo): between two blocks the yaw
     * jumps to the next one (or, about one time in seven, turns at 3-8 degrees per tick) while the pitch moves by
     * one degree per tick, each step rounded to the quantum on its own, so the same number of quanta every tick;
     * on the block the pitch stops and the random yaw offset is redrawn every tick while it breaks; every few
     * blocks it walks, levelling the pitch by one degree per tick. Modelled on the recording, not on Baritone's
     * code.
     */
    static void runMine121(Session s, int ticks) {
        Random r = s.r;
        double look113 = 2.0;
        int untilWalk = 2 + r.nextInt(5);
        while (s.tick < ticks) {
            double ey = s.eyeY(false);
            int bx;
            int by;
            int bz;
            do {
                bx = (int) Math.floor(s.x) + r.nextInt(7) - 3;
                by = 61 + r.nextInt(7);
                bz = (int) Math.floor(s.z) + r.nextInt(7) - 3;
            } while ((bx == (int) Math.floor(s.x) && bz == (int) Math.floor(s.z))
                    || Math.sqrt(Math.pow(bx + 0.5 - s.x, 2) + Math.pow(by + 0.5 - ey, 2)
                    + Math.pow(bz + 0.5 - s.z, 2)) > 4.3);
            boolean smoothYaw = r.nextDouble() < 0.15;
            double yawRate = 3.0 + r.nextDouble() * 5.0;
            int face = facingFace(s.x, ey, s.z, bx, by, bz);
            int hold = 6 + r.nextInt(25);
            boolean started = false;
            int guard = 0;
            while (s.tick < ticks && hold > 0 && guard++ < 300) {
                float[] target = lookAt(s.x, ey, s.z, bx + 0.5, by + 0.5, bz + 0.5, s.camYaw);
                float wantYaw = target[0];
                if (smoothYaw) {
                    double err = wantYaw - s.camYaw;
                    wantYaw = s.camYaw + (float) Math.max(-yawRate, Math.min(yawRate, err));
                }
                float pitchStep = Math.max(-1.0f, Math.min(1.0f, target[1] - s.camPitch));
                s.camYaw = mouseMove(s.camYaw, wantYaw + (float) yawJitter(r, look113), s.slider);
                s.camPitch = clampPitch(mouseMove(s.camPitch,
                        s.camPitch + pitchStep + (float) ((r.nextDouble() - 0.5) * 0.01), s.slider));
                if (started) {
                    hold--;
                } else if (Math.abs(target[1] - s.camPitch) < 1.0f
                        && looksAtBlock(s, s.camYaw, s.camPitch, false, bx, by, bz)) {
                    s.data.getBaritoneCheck().onDigStart(bx, by, bz, face);
                    started = true;
                }
                s.physics(s.camYaw, false, 0.0);
                s.send(s.camYaw, s.camPitch);
            }
            if (--untilWalk <= 0) {
                walkMine121(s, ticks, 1 + r.nextInt(4), look113);
                untilWalk = 2 + r.nextInt(5);
            }
        }
    }

    /** Baritone walking a few blocks between two veins: the yaw to the next block, the pitch levelled by a degree. */
    static void walkMine121(Session s, int ticks, int blocks, double look113) {
        Random r = s.r;
        int[] step = STEPS[r.nextInt(STEPS.length)];
        int destX = (int) Math.floor(s.x) + step[0];
        int destZ = (int) Math.floor(s.z) + step[1];
        int done = 0;
        int guard = 0;
        while (s.tick < ticks && done < blocks && guard++ < 400) {
            float[] target = lookAt(s.x, s.eyeY(false), s.z, destX + 0.5, s.y + 0.5, destZ + 0.5, s.camYaw);
            float desiredPitch = s.camPitch;
            if (desiredPitch < -20.0f) {
                desiredPitch += 1.0f;
            } else if (desiredPitch > 10.0f) {
                desiredPitch -= 1.0f;
            }
            s.camYaw = mouseMove(s.camYaw, target[0] + (float) yawJitter(r, look113), s.slider);
            s.camPitch = clampPitch(mouseMove(s.camPitch,
                    desiredPitch + (float) ((r.nextDouble() - 0.5) * 0.01), s.slider));
            s.physics(s.camYaw, true, 0.13);
            s.send(s.camYaw, s.camPitch);
            if ((int) Math.floor(s.x) == destX && (int) Math.floor(s.z) == destZ) {
                done++;
                destX += step[0];
                destZ += step[1];
            }
        }
    }

    /**
     * A controller through Steam Input ("joystick mouse"): the stick becomes mouse movement every frame and the
     * client turns by it frame by frame, so with the stick held still the tick repeats the same count (it changes
     * only when one frame more or less falls in the tick, or with the carried fraction). Movements: straight up or
     * down, diagonal, along the rim, and holding up or down while the thumb wiggles left and right (the worst case
     * for D: an equal pitch step with a yaw that reverses). Between two movements the stick rests.
     */
    static void runController(Session s, int ticks) {
        Random r = s.r;
        double period = 1000.0 / (60 + r.nextInt(85));
        double frameJitter = r.nextDouble() * 0.03;
        double full = (4.0 + r.nextDouble() * 14.0) / 50.0;
        double curve = r.nextDouble() < 0.4 ? 1.0 : 1.0 + r.nextDouble() * 1.5;
        double deadzone = 0.05 + r.nextDouble() * 0.1;
        double tremor = 0.002 + r.nextDouble() * 0.013;
        double clock = 0.0;
        double lastFrame = 0.0;
        double nextFrame = r.nextDouble() * period;
        while (s.tick < ticks) {
            int rest = 10 + r.nextInt(60);
            boolean walking = r.nextDouble() < 0.6;
            for (int i = 0; i < rest && s.tick < ticks; i++) {
                clock += 50.0;
                while (nextFrame <= clock) {
                    lastFrame = nextFrame;
                    nextFrame += period * (1.0 + r.nextGaussian() * frameJitter);
                }
                s.physics(s.camYaw, walking, 0.13);
                s.send(s.camYaw, s.camPitch);
            }
            int mode = r.nextInt(4);
            int length = 6 + r.nextInt(55);
            double sign = r.nextBoolean() ? 1.0 : -1.0;
            double hold = 0.3 + r.nextDouble() * 0.7;
            double angle = r.nextDouble() * Math.PI * 2.0;
            double spin = (0.5 + r.nextDouble() * 1.5) * Math.PI * 2.0 * (r.nextBoolean() ? 1.0 : -1.0);
            double wiggleHz = 2.0 + r.nextDouble() * 3.5;
            double wiggle = 0.1 + r.nextDouble() * 0.3;
            double arc = (r.nextDouble() - 0.5) * 0.6;
            double driftX = 0.0;
            double driftY = 0.0;
            double start = clock;
            for (int i = 0; i < length && s.tick < ticks; i++) {
                clock += 50.0;
                driftX += r.nextGaussian() * tremor;
                driftY += r.nextGaussian() * tremor;
                double yaw = 0.0;
                double pitch = 0.0;
                while (nextFrame <= clock) {
                    double t = (nextFrame - start) / 1000.0;
                    double sx;
                    double sy;
                    switch (mode) {
                        case 0:
                            sx = 0.0;
                            sy = sign * hold;
                            break;
                        case 1:
                            sx = Math.cos(angle) * hold;
                            sy = Math.sin(angle) * hold;
                            break;
                        case 2:
                            sx = Math.cos(angle + spin * t);
                            sy = Math.sin(angle + spin * t);
                            break;
                        default:
                            sx = wiggle * Math.sin(2.0 * Math.PI * wiggleHz * t);
                            sy = sign * (hold + arc * sx * sx);
                            break;
                    }
                    sx += driftX + r.nextGaussian() * tremor;
                    sy += driftY + r.nextGaussian() * tremor;
                    double m = Math.hypot(sx, sy);
                    if (m > 1.0) {
                        sx /= m;
                        sy /= m;
                        m = 1.0;
                    }
                    double dt = nextFrame - lastFrame;
                    if (m > deadzone) {
                        double out = Math.pow((m - deadzone) / (1.0 - deadzone), curve) * full * dt;
                        yaw += out * sx / m;
                        pitch -= out * sy / m;
                    }
                    lastFrame = nextFrame;
                    nextFrame += period * (1.0 + r.nextGaussian() * frameJitter);
                }
                s.mouse(yaw, pitch);
                s.physics(s.camYaw, walking, 0.13);
                s.send(s.camYaw, s.camPitch);
            }
        }
    }

    /**
     * A mouse shaken right and left at 3-7 Hz while the hand drags the pitch up or down by 3-8 counts per tick;
     * the drag changes from one tick to the next by cv (at least 0.3 counts), plus up to 5% of the shake on the
     * vertical. Real hands change far more: the legit recordings never repeat a step of 3+ quanta five ticks in a
     * row, so cv 0.25-0.5 is already steadier than them and 0.10-0.15 is a limit case.
     */
    static void runShakeDrag(Session s, int ticks, double cvMin, double cvMax) {
        Random r = s.r;
        HumanMouse mouse = new HumanMouse(s, 0.4);
        while (s.tick < ticks) {
            int calm = 60 + r.nextInt(140);
            for (int i = 0; i < calm && s.tick < ticks; i++) {
                mouse.tickExplorer(false);
                s.physics(s.camYaw, true, 0.13);
                s.send(s.camYaw, s.camPitch);
            }
            double hz = 3.0 + r.nextDouble() * 4.0;
            double amplitude = 0.5 + r.nextDouble() * 2.5;
            double phase = r.nextDouble() * Math.PI * 2.0;
            double drag = (3.0 + r.nextDouble() * 5.0) * (r.nextBoolean() ? 1.0 : -1.0);
            double cv = cvMin + r.nextDouble() * (cvMax - cvMin);
            double coupling = r.nextDouble() * 0.05;
            boolean walking = r.nextBoolean();
            int burst = 20 + r.nextInt(60);
            double before = 0.0;
            for (int i = 1; i <= burst && s.tick < ticks; i++) {
                double level = amplitude * Math.sin(2.0 * Math.PI * hz * i / 20.0 + phase)
                        * (1.0 + r.nextGaussian() * 0.15);
                double delta = level - before;
                before = level;
                double counts = drag + r.nextGaussian() * Math.max(0.3, Math.abs(drag) * cv);
                s.mouse(delta, counts * s.quantum() + delta * coupling * r.nextGaussian());
                s.physics(s.camYaw, walking, 0.13);
                s.send(s.camYaw, s.camPitch);
            }
        }
    }

    /** The spyglass: the factor loses its 8 (quantum / 8) while the hand pans slowly; then normal again. */
    static void runZoom(Session s, int ticks) {
        Random r = s.r;
        HumanMouse mouse = new HumanMouse(s, 0.35);
        double slider = s.slider;
        while (s.tick < ticks) {
            int normal = 60 + r.nextInt(300);
            for (int i = 0; i < normal && s.tick < ticks; i++) {
                mouse.tickExplorer(false);
                s.physics(s.camYaw, i % 100 < 60, 0.13);
                s.send(s.camYaw, s.camPitch);
            }
            s.setMouse(slider, true);
            int scoped = 40 + r.nextInt(200);
            double vYaw = 0.0;
            double vPitch = 0.0;
            double wantYaw = 0.0;
            double wantPitch = 0.0;
            for (int i = 0; i < scoped && s.tick < ticks; i++) {
                if (i % 30 == 0) {
                    wantYaw = r.nextGaussian() * 12.0;
                    wantPitch = r.nextGaussian() * 5.0;
                }
                // counts per tick, as the hand moves the same with the spyglass
                vYaw = vYaw * 0.8 + wantYaw * 0.2 + r.nextGaussian() * 1.5;
                vPitch = vPitch * 0.8 + wantPitch * 0.2 + r.nextGaussian() * 0.8;
                s.mouse(vYaw * s.quantum(), vPitch * s.quantum());
                s.physics(s.camYaw, false, 0.0);
                s.send(s.camYaw, s.camPitch);
            }
            s.setMouse(slider, false);
        }
    }

    /** Changes the sensitivity slider every 60-200 seconds while walking and looking around. */
    static void runSensChange(Session s, int ticks) {
        Random r = s.r;
        HumanMouse mouse = new HumanMouse(s, 0.35);
        int next = 1200 + r.nextInt(2800);
        boolean walking = true;
        int walkLeft = 40;
        while (s.tick < ticks) {
            if (--next <= 0) {
                s.setMouse((10 + r.nextInt(123)) / 142.0, false);
                next = 1200 + r.nextInt(2800);
            }
            if (--walkLeft <= 0) {
                walking = r.nextDouble() < 0.7;
                walkLeft = 20 + r.nextInt(120);
            }
            mouse.tickExplorer(false);
            s.physics(s.camYaw, walking, 0.13);
            s.send(s.camYaw, s.camPitch);
        }
    }

    /**
     * Pillaring: the view down to 90 (the pitch clamps there while the hand keeps pushing), a block under the feet
     * every jump with the hand moving a little, then the view back up; in between it walks and looks around.
     */
    static void runPillar(Session s, int ticks) {
        Random r = s.r;
        HumanMouse mouse = new HumanMouse(s, 0.35);
        while (s.tick < ticks) {
            int walk = 40 + r.nextInt(200);
            for (int i = 0; i < walk && s.tick < ticks; i++) {
                mouse.tickExplorer(false);
                s.physics(s.camYaw, i < walk * 0.7, 0.13);
                s.send(s.camYaw, s.camPitch);
            }
            double gain = 0.35 + r.nextDouble() * 0.35;
            float down = 90.0f + (float) (r.nextDouble() * 20.0);
            for (int i = 0; i < 25 && s.tick < ticks && s.camPitch < 89.5f; i++) {
                humanAim(s, s.camYaw, down, gain);
                s.physics(s.camYaw, false, 0.0);
                s.send(s.camYaw, s.camPitch);
            }
            int blocks = 3 + r.nextInt(12);
            for (int b = 0; b < blocks && s.tick < ticks; b++) {
                int jump = 9 + r.nextInt(4);
                for (int i = 0; i < jump && s.tick < ticks; i++) {
                    s.turn(r.nextDouble() < 0.4 ? r.nextInt(5) - 2 : 0, r.nextDouble() < 0.5 ? r.nextInt(4) - 1 : 0);
                    if (i == 4) {
                        s.data.getBaritoneCheck().onBlockClick((int) Math.floor(s.x), 63, (int) Math.floor(s.z), 1);
                    }
                    s.physics(s.camYaw, false, 0.0);
                    s.send(s.camYaw, s.camPitch);
                }
            }
            float up = (float) (r.nextGaussian() * 10.0 + 5.0);
            gain = 0.3 + r.nextDouble() * 0.35;
            for (int i = 0; i < 25 && s.tick < ticks && Math.abs(s.camPitch - up) > 0.8f; i++) {
                humanAim(s, s.camYaw + (float) (r.nextGaussian() * 3.0), up, gain);
                s.physics(s.camYaw, false, 0.0);
                s.send(s.camYaw, s.camPitch);
            }
        }
    }

    // =====================================================================
    //  real recordings through the baritone check
    // =====================================================================

    /**
     * The recordings (files, or folders for all their .csv) with #AIM rows through the baritone check only: per
     * tick the movement to the eyes the next tick starts from, the rotation, the tick end, as a 1.21.2+ client.
     * Prints every flag and every D run with the clock time (from the file name) and a count every 30 seconds, so
     * the parts of a session (#mine, #goto) can be told apart. The recordings are only read.
     */
    static void traccia(String[] paths) throws IOException {
        List<Path> files = new ArrayList<>();
        for (String a : paths) {
            Path p = Paths.get(a);
            if (Files.isDirectory(p)) {
                try (Stream<Path> list = Files.list(p)) {
                    list.filter(f -> f.toString().endsWith(".csv")).sorted().forEach(files::add);
                }
            } else {
                files.add(p);
            }
        }
        int flagged = 0;
        int replayed = 0;
        for (Path f : files) {
            List<Traccia.Tick> ticks = Traccia.readTicks(f);
            if (ticks == null) {
                System.out.println(f.getFileName() + ": no #AIM rows, skipped");
                continue;
            }
            replayed++;
            if (replayBaritone(f.getFileName().toString(), ticks) > 0) {
                flagged++;
            }
        }
        System.out.println();
        System.out.println(flagged + "/" + replayed + " recordings with a baritone flag");
    }

    /** The second of the day a recording started at, from its name (...-20261122-135254.csv); 0 if unknown. */
    static int startSecond(String name) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[-_]\\d{8}-(\\d{2})(\\d{2})(\\d{2})").matcher(name);
        return m.find() ? Integer.parseInt(m.group(1)) * 3600 + Integer.parseInt(m.group(2)) * 60
                + Integer.parseInt(m.group(3)) : 0;
    }

    static String clockTime(int second) {
        int sec = second % 86400;
        return String.format(Locale.ROOT, "%02d:%02d:%02d", sec / 3600, sec / 60 % 60, sec % 60);
    }

    /** One recording through the baritone check; returns how many flags. */
    static int replayBaritone(String name, List<Traccia.Tick> ticks) {
        int start = startSecond(name);
        int[] now = {0};
        Map<Character, Integer> byType = new TreeMap<>();
        // per 30 s: D runs, D runs with a computed yaw, flags
        Map<Integer, int[]> blocks = new TreeMap<>();
        List<String> lines = new ArrayList<>();
        PlayerData d = new PlayerData(new UUID(0x7BL, name.hashCode()), "traccia");
        d.setEntityId(9);
        MovementContext c = d.getContext();
        c.attributesKnown = true;
        c.attrBlockRange = 4.5;
        Check.testSink = (check, info) -> {
            if (!check.getName().equals("baritone")) {
                return;
            }
            byType.merge(info.charAt(0), 1, Integer::sum);
            blocks.computeIfAbsent(now[0] / 600, k -> new int[3])[2]++;
            lines.add(clockTime(start + now[0] / 20) + " FLAG " + info);
        };
        dev.prisma.ac.check.world.BaritoneCheck.testTrace = line -> {
            if (line.contains("baritone D pitch")) {
                int[] b = blocks.computeIfAbsent(now[0] / 600, k -> new int[3]);
                b[0]++;
                if (line.contains("calcolato") || line.contains("computed")) {
                    b[1]++;
                }
                lines.add(clockTime(start + now[0] / 20) + " " + line.replaceAll("&[0-9a-fk-or]", ""));
            }
        };
        long clock = 10_000_000L;
        Clock.set(clock);
        double[] last = null;
        for (int i = 0; i < ticks.size(); i++) {
            now[0] = i;
            Traccia.Tick t = ticks.get(i);
            clock += 50L;
            Clock.set(clock);
            double[] end = i + 1 < ticks.size() ? ticks.get(i + 1).eye : t.eye;
            boolean moved = last == null || end[0] != last[0] || end[1] != last[1] || end[2] != last[2];
            if (moved || t.rotated) {
                d.countMovePacket();
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                if (moved) {
                    d.handleMovement(end[1] - 1.62, end[0], end[2], true);
                }
                if (t.rotated) {
                    d.handleRotation(new Vec2f(t.yaw, t.pitch));
                }
            }
            last = end;
            d.onTickEnd();
        }
        Check.testSink = null;
        dev.prisma.ac.check.world.BaritoneCheck.testTrace = null;
        int total = 0;
        for (int v : byType.values()) {
            total += v;
        }
        System.out.printf(Locale.ROOT, "%n%s: %d ticks (%s-%s), baritone flags %d %s%n", name, ticks.size(),
                clockTime(start), clockTime(start + ticks.size() / 20), total, byType);
        for (String l : lines) {
            System.out.println("  " + l);
        }
        if (!blocks.isEmpty()) {
            System.out.println("  every 30 s: start, D (with a computed yaw), flags");
            blocks.forEach((k, b) -> System.out.printf(Locale.ROOT, "  %s  D %d (%d)  flag %d%n",
                    clockTime(start + k * 30), b[0], b[1], b[2]));
        }
        return total;
    }

    /** Limit cases: shown, but a flag there does not fail the bench. */
    static boolean limitCase(Profile p) {
        return p == Profile.HUMAN_WIGGLER_PURE || p == Profile.HUMAN_SHAKEDRAG_STEADY;
    }

    // =====================================================================
    //  run
    // =====================================================================

    static Result run(Profile p, long seed, int seconds) {
        Session s = new Session(seed);
        if (dev.prisma.ac.check.world.BaritoneCheck.testTrace == null) {
            dev.prisma.ac.check.world.BaritoneCheck.testTrace = s.result::trace;
        }
        int ticks = seconds * 20;
        switch (p) {
            case HUMAN_EXPLORER: runExplorer(s, ticks, false); break;
            case HUMAN_PANNER: runExplorer(s, ticks, true); break;
            case HUMAN_MINER: runMiner(s, ticks); break;
            case HUMAN_BUILDER: runBuilder(s, ticks); break;
            case HUMAN_WIGGLER: runWiggler(s, ticks, 0.05); break;
            case HUMAN_WIGGLER_PURE: runWiggler(s, ticks, 0.0); break;
            case HUMAN_TREMOR: runTremor(s, ticks); break;
            case HUMAN_CENTERLINE: runCenterline(s, ticks); break;
            case BARITONE_MINE121: runMine121(s, ticks); break;
            case HUMAN_CONTROLLER: runController(s, ticks); break;
            case HUMAN_SHAKEDRAG: runShakeDrag(s, ticks, 0.25, 0.5); break;
            case HUMAN_SHAKEDRAG_STEADY: runShakeDrag(s, ticks, 0.10, 0.15); break;
            case HUMAN_ZOOM: runZoom(s, ticks); break;
            case HUMAN_SENSCHANGE: runSensChange(s, ticks); break;
            case HUMAN_PILLAR: runPillar(s, ticks); break;
            default: runBaritone(s, p, ticks); break;
        }
        Check.testSink = null;
        dev.prisma.ac.check.world.BaritoneCheck.testTrace = null;
        return s.result;
    }

    static String rate(int part, int total) {
        return total == 0 ? "-" : String.format(Locale.ROOT, "%.1f%% (%d)", 100.0 * part / total, total);
    }

    public static void main(String[] args) throws IOException {
        PeStub.install();
        if (args.length > 0 && args[0].equals("traccia")) {
            Clock.set(1_000_000L);
            traccia(Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        if (args.length > 0 && args[0].equals("info")) {
            // info <PROFILE> [seconds] [filter]: the debug lines of one session
            Profile p = Profile.valueOf(args[1]);
            int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 60;
            String only = args.length > 3 ? args[3] : "";
            Clock.set(1_000_000L);
            dev.prisma.ac.check.world.BaritoneCheck.testTrace = line -> {
                if (line.contains(only)) {
                    System.out.println(line.replaceAll("&[0-9a-f]", ""));
                }
            };
            Result res = run(p, p.ordinal() * 100_003L + 17L, seconds);
            dev.prisma.ac.check.world.BaritoneCheck.testTrace = null;
            System.out.println("violations: " + res.violations + " " + res.byType);
            return;
        }
        int sessions = args.length > 0 ? Integer.parseInt(args[0]) : 30;
        int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 180;
        // then "legacy" and/or the names of the profiles to run (all when none)
        List<Profile> chosen = new ArrayList<>();
        for (int i = 2; i < args.length; i++) {
            if (args[i].equals("legacy")) {
                legacy = true;
            } else if (args[i].equals("mostraD")) {
                showD = true;
            } else {
                chosen.add(Profile.valueOf(args[i]));
            }
        }
        if (chosen.isEmpty()) {
            chosen.addAll(Arrays.asList(Profile.values()));
        }
        Clock.set(1_000_000L);
        System.out.printf(Locale.ROOT, "Check baritone: %d sessions of %d s per profile%s%n%n", sessions, seconds,
                legacy ? ", client without tick end" : "");
        System.out.printf(Locale.ROOT, "%-50s %8s %7s %8s  %-13s %-13s %-13s %-13s %s%n", "profile", "sessions",
                "flag/h", "first(s)", "A exact", "B suspect", "C exact", "D computed", "violations");
        int failures = 0;
        for (Profile p : chosen) {
            int flagged = 0;
            long firstSum = 0;
            Result all = new Result();
            for (int i = 0; i < sessions; i++) {
                Result res = run(p, p.ordinal() * 100_003L + i * 7919L + 17L, seconds);
                all.add(res);
                if (res.violations > 0) {
                    flagged++;
                    firstSum += res.firstFlagTick;
                }
            }
            double hours = sessions * seconds / 3600.0;
            String first = flagged == 0 ? "-" : String.format(Locale.ROOT, "%.0f", firstSum / (double) flagged / 20.0);
            System.out.printf(Locale.ROOT, "%-50s %7.0f%% %7.2f %8s  %-13s %-13s %-13s %-13s %s%n",
                    (p.cheat ? "[cheat] " : "[human] ") + p.label,
                    100.0 * flagged / sessions, all.violations / hours, first,
                    rate(all.aExact, all.aEvents), rate(all.bSuspicious, all.bWindows),
                    rate(all.cExact, all.cSamples), rate(all.dComputed, all.dRuns), all.byType);
            if (!p.cheat && !limitCase(p) && all.violations > 0) {
                failures++;
            }
        }
        System.out.println();
        System.out.println(failures == 0 ? "OK: no human flagged" : "ERROR: humans flagged in " + failures
                + " profiles");
        if (failures > 0) {
            System.exit(1);
        }
    }
}
