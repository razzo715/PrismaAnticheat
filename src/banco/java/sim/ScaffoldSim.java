package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlaceInfo;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.TickTape;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 0.12: scaffold bench. Humans building, bridging and pillaring
 * against the scaffolds of Wurst, Meteor, Raven, LiquidBounce and an
 * injected client, the way they really do it (see the ScaffoldCheck Javadoc).
 *
 * The client is simulated where it matters: the crosshair ray as in the client
 * (Mth sine table, AABB.clip, clicked point written as float), the
 * mouse in whole sensitivity steps, the order of the tick's packets
 * (slot, click, swing, movement, tick end), the server judging with the
 * position and rotation of the last movement received, the judgment
 * deferred to the closed tick like WorldListener.
 *
 *   ./gradlew bancoScaffold   (arguments: sessions per profile, seconds)
 */
public final class ScaffoldSim {

    // =====================================================================
    //  the crosshair ray, as in the client
    // =====================================================================

    private static final float[] SIN = new float[65536];

    static {
        for (int i = 0; i < SIN.length; i++) {
            SIN[i] = (float) Math.sin(i * Math.PI * 2.0 / 65536.0);
        }
    }

    static float sin(float v) {
        return SIN[(int) (v * 10430.378F) & 65535];
    }

    static float cos(float v) {
        return SIN[(int) (v * 10430.378F + 16384.0F) & 65535];
    }

    /** Entity.calculateViewVector: float and sine table. */
    static double[] view(float yaw, float pitch) {
        float f = pitch * ((float) Math.PI / 180F);
        float g = -yaw * ((float) Math.PI / 180F);
        float h = cos(g);
        float i = sin(g);
        float j = cos(f);
        float k = sin(f);
        return new double[]{i * j, -k, h * j};
    }

    /** A block hit by the ray. face: 0 down, 1 up, 2 north, 3 south, 4 west, 5 east. */
    static final class Hit {
        int x;
        int y;
        int z;
        int face;
        double lx;
        double ly;
        double lz;
        double t;
    }

    static final int[][] NORMAL = {{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}};

    static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (long) (y & 0xFFF);
    }

    /** AABB.clip on a full cube, as in the client (1e-7 margins included). */
    static Hit clipCube(double fx, double fy, double fz, double dx, double dy, double dz, int bx, int by, int bz) {
        double[] ds = {1.0};
        int face = -1;
        if (dx > 1.0E-7) {
            face = clipPoint(ds, face, dx, dy, dz, bx, by, by + 1, bz, bz + 1, 4, fx, fy, fz);
        } else if (dx < -1.0E-7) {
            face = clipPoint(ds, face, dx, dy, dz, bx + 1, by, by + 1, bz, bz + 1, 5, fx, fy, fz);
        }
        if (dy > 1.0E-7) {
            face = clipPoint(ds, face, dy, dz, dx, by, bz, bz + 1, bx, bx + 1, 0, fy, fz, fx);
        } else if (dy < -1.0E-7) {
            face = clipPoint(ds, face, dy, dz, dx, by + 1, bz, bz + 1, bx, bx + 1, 1, fy, fz, fx);
        }
        if (dz > 1.0E-7) {
            face = clipPoint(ds, face, dz, dx, dy, bz, bx, bx + 1, by, by + 1, 2, fz, fx, fy);
        } else if (dz < -1.0E-7) {
            face = clipPoint(ds, face, dz, dx, dy, bz + 1, bx, bx + 1, by, by + 1, 3, fz, fx, fy);
        }
        if (face < 0) {
            return null;
        }
        Hit h = new Hit();
        h.x = bx;
        h.y = by;
        h.z = bz;
        h.face = face;
        h.t = ds[0];
        h.lx = fx + ds[0] * dx;
        h.ly = fy + ds[0] * dy;
        h.lz = fz + ds[0] * dz;
        return h;
    }

    private static int clipPoint(double[] ds, int face, double a, double b, double c, double plane,
                                 double minB, double maxB, double minC, double maxC, int result,
                                 double fromA, double fromB, double fromC) {
        double d = (plane - fromA) / a;
        double e = fromB + d * b;
        double f = fromC + d * c;
        if (0.0 < d && d < ds[0] && minB - 1.0E-7 < e && e < maxB + 1.0E-7 && minC - 1.0E-7 < f && f < maxC + 1.0E-7) {
            ds[0] = d;
            return result;
        }
        return face;
    }

    // =====================================================================
    //  results
    // =====================================================================

    static final class Result {
        int sessions;
        int flaggedSessions;
        long firstFlagTicks;
        int placements;
        final Map<Character, Integer> signals = new TreeMap<>();
    }

    private static final Pattern LETTER = Pattern.compile("(?:^| )([A-Z]): ");

    // =====================================================================
    //  the session: a client sending packets to a PlayerData
    // =====================================================================

    static final class Session {
        final Random r;
        final PlayerData data;
        final int protocol;
        final boolean modern;
        final Set<Long> world = new HashSet<>();
        final List<PlaceInfo> pending = new ArrayList<>();
        final List<Integer> pendingTries = new ArrayList<>();
        final double mouseFactor;
        double carryYaw;
        double carryPitch;
        double x;
        double y = 64.0;
        double z;
        double vy;
        boolean onGround = true;
        boolean sneaking;
        float camYaw;
        float camPitch;
        /** last position and rotation SENT (the ones the server has) */
        double sx = Double.NaN;
        double sy = Double.NaN;
        double sz = Double.NaN;
        float syaw = Float.NaN;
        float spitch = Float.NaN;
        int slot;
        /** bridges towards -z: the front-most block of the row (0, 63, frontier) */
        int frontier;
        int tick;
        int flags;
        int firstFlagTick = -1;
        int placements;
        final Map<Character, Integer> signals = new TreeMap<>();
        /** 0.12.1: tick ends to hold back (not sent) and the held ones to send later */
        int holdTickEnds;
        int heldTickEnds;

        Session(long seed, int protocol) {
            r = new Random(seed);
            this.protocol = protocol;
            this.modern = protocol >= PlayerData.PROTOCOL_1_21_2;
            data = new PlayerData(new UUID(0x5CAFL, seed), "sim");
            data.setEntityId(9);
            data.setClientProtocol(protocol);
            MovementContext c = data.getContext();
            c.attributesKnown = true;
            c.attrBlockRange = 4.5;
            double slider = r.nextDouble() < 0.33 ? 0.5 : (10 + r.nextInt(123)) / 142.0;
            double f = slider * (double) 0.6f + (double) 0.2f;
            mouseFactor = f * f * f * 8.0;
            Check.testSink = (check, info) -> {
                // 0.12: godbridge too (the Telly reset is one of its signals)
                if (!check.getName().equals("scaffold") && !check.getName().equals("godbridge")) {
                    return;
                }
                flags++;
                if (firstFlagTick < 0) {
                    firstFlagTick = tick;
                }
                Matcher m = LETTER.matcher(info);
                while (m.find()) {
                    signals.merge(m.group(1).charAt(0), 1, Integer::sum);
                }
            };
            // the first rotation only serves as a reference in PlayerData
            data.handleRotation(new Vec2f(0f, 0f));
        }

        double eyeHeight() {
            return sneaking ? 1.27 : 1.62;
        }

        /** The rotation the server has (before the first movement: the view). */
        float sentYaw() {
            return Float.isNaN(syaw) ? camYaw : syaw;
        }

        float sentPitch() {
            return Float.isNaN(spitch) ? camPitch : spitch;
        }

        /** The mouse: desired degrees -> whole steps, the remainder stays in the sensor. */
        void mouse(double degYaw, double degPitch) {
            double q = mouseFactor * 0.15;
            double cy = degYaw / q + carryYaw;
            double cp = degPitch / q + carryPitch;
            long ny = Math.round(cy);
            long np = Math.round(cp);
            carryYaw = cy - ny;
            carryPitch = cp - np;
            camYaw += (float) (ny * mouseFactor) * 0.15f;
            camPitch = Math.max(-90f, Math.min(90f, camPitch + (float) (np * mouseFactor) * 0.15f));
        }

        /** Turns towards (yaw, pitch): a fraction of the turn, with a bit of hand jitter. */
        void aim(float yaw, float pitch, double fraction, double noise) {
            double dy = wrap(yaw - camYaw) * fraction + r.nextGaussian() * noise;
            double dp = (pitch - camPitch) * fraction + r.nextGaussian() * noise;
            mouse(dy, dp);
        }

        /** The rotations to look at the point (px, py, pz) from the eyes. */
        float[] lookAt(double px, double py, double pz) {
            double dx = px - x;
            double dy = py - (y + eyeHeight());
            double dz = pz - z;
            float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            float pitch = (float) Math.toDegrees(-Math.atan2(dy, Math.hypot(dx, dz)));
            return new float[]{yaw, pitch};
        }

        /** The client's crosshair: the first full block on the ray within 4.5. */
        Hit pick(float yaw, float pitch) {
            double[] d = view(yaw, pitch);
            double ex = x;
            double ey = y + eyeHeight();
            double ez = z;
            double range = 4.5;
            double dx = d[0] * range;
            double dy = d[1] * range;
            double dz = d[2] * range;
            Hit best = null;
            for (long k : world) {
                int bx = (int) (k >> 38);
                int bz = (int) ((k << 26) >> 38);
                int by = (int) ((k << 52) >> 52);
                if (Math.abs(bx + 0.5 - ex) > 6 || Math.abs(bz + 0.5 - ez) > 6 || Math.abs(by + 0.5 - ey) > 6) {
                    continue;
                }
                Hit h = clipCube(ex, ey, ez, dx, dy, dz, bx, by, bz);
                if (h != null && (best == null || h.t < best.t)) {
                    best = h;
                }
            }
            return best;
        }

        // ---------------------------------------------------- the packets

        void slotChange(int newSlot) {
            if (newSlot == slot) {
                return;
            }
            slot = newSlot;
            data.getTickTape().onSlotChange(newSlot);
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SLOT_CHANGE, newSlot));
        }

        /** USE_ITEM_ON as the client writes it (point as float, 1/16 for 1.8). */
        void useItemOn(Hit h, float cx, float cy, float cz) {
            if (protocol < 315) {
                cx = (int) (cx * 16.0f) / 16.0f;
                cy = (int) (cy * 16.0f) / 16.0f;
                cz = (int) (cz * 16.0f) / 16.0f;
            }
            data.onTickAction();
            data.getScaffoldCheck().onPlacementPacket(h.face, cx, cy, cz, h.x, h.y, h.z, protocol >= 477 ? 0 : -1);
            // like RotationListener: the click also goes to godbridge
            data.getGodBridgeCheck().onBlockClick(h.x, h.y, h.z, h.face);
            data.getTickTape().onUseItemOn(h.x, h.y, h.z, h.face, cx, cy, cz,
                    protocol >= 477 ? Boolean.FALSE : null, TickTape.MAIN_HAND, tick);
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.USE, 0));
            serverPlace(h, cx, cy, cz);
        }

        void useItemOn(Hit h) {
            useItemOn(h, (float) (h.lx - h.x), (float) (h.ly - h.y), (float) (h.lz - h.z));
        }

        void swing() {
            data.getTickTape().onSwing(TickTape.MAIN_HAND);
            data.onSwingPacket();
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
        }

        void useItem() {
            data.onUseItemPacket();
            data.onTickAction();
            data.getTickTape().onUseItem(TickTape.MAIN_HAND);
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.USE, 0));
        }

        /** A movement (like handleFlying): sent only if something changed. */
        void sendMove(float yaw, float pitch, boolean always) {
            boolean moved = x != sx || y != sy || z != sz;
            boolean rotated = yaw != syaw || pitch != spitch;
            if (!moved && !rotated && !always) {
                return;
            }
            if (moved) {
                data.countMovePacket();
            }
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            data.getTickTape().onMove();
            if (moved) {
                data.handleMovement(y, x, z, onGround);
            }
            if (rotated) {
                data.handleRotation(new Vec2f(yaw, pitch));
            }
            sx = x;
            sy = y;
            sz = z;
            syaw = yaw;
            spitch = pitch;
        }

        /** Client tick end, and the deferred judgment as in WorldListener. */
        void endTick() {
            if (modern && holdTickEnds > 0) {
                // 0.12.1: the tick end held back (the server runs its ticks anyway)
                holdTickEnds--;
                heldTickEnds++;
            } else if (modern) {
                for (; heldTickEnds > 0; heldTickEnds--) {
                    data.onTickEnd();
                }
                data.onTickEnd();
            }
            Iterator<PlaceInfo> it = pending.iterator();
            int i = 0;
            while (it.hasNext()) {
                PlaceInfo info = it.next();
                int tries = pendingTries.get(i);
                boolean done = data.getScaffoldCheck().checkRotation(info, tries >= 3);
                done &= data.getScaffoldCheck().judgeOrder(info, tries >= 3);
                if (done) {
                    it.remove();
                    pendingTries.remove(i);
                } else {
                    pendingTries.set(i, tries + 1);
                    i++;
                }
            }
            tick++;
            Clock.set(Clock.millis() + 50L);
        }

        /**
         * The server processes the click (packets in order: this tick's
         * movement has not arrived yet): PlayerInteractEvent, then the
         * placement if the cell is free, and the PlaceInfo the way
         * WorldListener builds it.
         */
        void serverPlace(Hit h, float cx, float cy, float cz) {
            data.getTickTape().beginInteraction(h.x, h.y, h.z, TickTape.MAIN_HAND);
            int px = h.x + NORMAL[h.face][0];
            int py = h.y + NORMAL[h.face][1];
            int pz = h.z + NORMAL[h.face][2];
            if (world.contains(key(px, py, pz)) || intersectsPlayer(px, py, pz)) {
                return;
            }
            double sxx = Double.isNaN(sx) ? x : sx;
            double syy = Double.isNaN(sy) ? y : sy;
            double szz = Double.isNaN(sz) ? z : sz;
            float ryaw = Float.isNaN(syaw) ? camYaw : syaw;
            float rpitch = Float.isNaN(spitch) ? camPitch : spitch;
            // angle of A with the server rotation (the one from the previous tick)
            double[] d = view(ryaw, rpitch);
            int[] n = NORMAL[h.face];
            double angle = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, -(d[0] * n[0] + d[1] * n[1] + d[2] * n[2])))));
            PlaceInfo info = new PlaceInfo(angle, false, sneaking, !onGround,
                    data.movedWithin(1000L) || data.isMovingHorizontally(), false)
                    .withGeometry(sxx, syy, szz, new double[]{1.62, 1.27, 0.4},
                            new double[]{h.x, h.y, h.z, h.x + 1, h.y + 1, h.z + 1},
                            n[0], n[1], n[2], new double[]{cx, cy, cz}, false, 4.5, 0.0, 0.0, ryaw, false)
                    .withFullCube(true).withIrregularShape(false);
            TickTape.UseStamp stamp = data.getTickTape().pollUseStamp(h.x, h.y, h.z, TickTape.MAIN_HAND);
            data.getScaffoldCheck().stamp(info, h.x, h.y, h.z, stamp);
            info.withTape(stamp, false);
            data.handleBlockPlace(info);
            pending.add(info);
            pendingTries.add(0);
            world.add(key(px, py, pz));
            placements++;
        }

        boolean intersectsPlayer(int bx, int by, int bz) {
            double h = sneaking ? 1.5 : 1.8;
            return bx < x + 0.3 && bx + 1 > x - 0.3 && bz < z + 0.3 && bz + 1 > z - 0.3 && by < y + h && by + 1 > y;
        }

        void platform(int radius) {
            for (int i = -radius; i <= radius; i++) {
                for (int j = -radius; j <= radius; j++) {
                    world.add(key(i, 63, j));
                }
            }
        }

        /** Jump as in the client (0.42, then gravity 0.08 and friction 0.98): rises by 1.25. */
        void jumpPhysics(double groundY) {
            if (onGround) {
                return;
            }
            y += vy;
            vy = (vy - 0.08) * 0.98;
            if (y <= groundY) {
                y = groundY;
                vy = 0;
                onGround = true;
            }
        }
    }

    static double wrap(double deg) {
        double d = deg % 360.0;
        if (d >= 180.0) {
            d -= 360.0;
        }
        if (d < -180.0) {
            d += 360.0;
        }
        return d;
    }

    // =====================================================================
    //  the profiles
    // =====================================================================

    interface Profile {
        void run(Session s, int ticks);
    }

    /** Builds on the faces of the surrounding blocks: aims with the mouse, sometimes with a snap. */
    static void builder(Session s, int ticks) {
        s.platform(4);
        s.x = 0.5 + s.r.nextDouble() * 0.4 - 0.2;
        s.z = 0.5 + s.r.nextDouble() * 0.4 - 0.2;
        s.camPitch = 20f;
        int[] target = null;
        float[] aimAt = null;
        int aimTicks = 0;
        for (int t = 0; t < ticks; t++) {
            if (s.r.nextDouble() < 0.02) {
                s.slotChange(s.r.nextInt(9));
            }
            if (s.r.nextDouble() < 0.01) {
                s.sneaking = !s.sneaking;
            }
            if (target == null || aimTicks > 40) {
                target = chooseFace(s);
                aimTicks = 0;
                if (target != null) {
                    int[] n = NORMAL[target[3]];
                    double px = target[0] + 0.5 + n[0] * 0.5 + (n[0] == 0 ? s.r.nextDouble() * 0.8 - 0.4 : 0);
                    double py = target[1] + 0.5 + n[1] * 0.5 + (n[1] == 0 ? s.r.nextDouble() * 0.8 - 0.4 : 0);
                    double pz = target[2] + 0.5 + n[2] * 0.5 + (n[2] == 0 ? s.r.nextDouble() * 0.8 - 0.4 : 0);
                    aimAt = s.lookAt(px, py, pz);
                    if (s.r.nextDouble() < 0.25) {
                        // snap: the whole turn in one tick, and click immediately
                        s.aim(aimAt[0], aimAt[1], 1.0, 0.3);
                    }
                }
            }
            if (aimAt != null) {
                s.aim(aimAt[0], aimAt[1], 0.35 + s.r.nextDouble() * 0.4, 0.4);
                aimTicks++;
            }
            // the client tick: crosshair, click, swing
            Hit h = s.pick(s.camYaw, s.camPitch);
            if (target != null && h != null && aimTicks >= 1 && s.r.nextDouble() < 0.6) {
                s.useItemOn(h);
                s.swing();
                target = null;
            }
            // a few steps and a jump now and then
            if (s.onGround && s.r.nextDouble() < 0.01) {
                s.onGround = false;
                s.vy = 0.42;
            }
            s.jumpPhysics(64.0);
            if (s.r.nextDouble() < 0.05) {
                double nx = s.x + s.r.nextGaussian() * 0.08;
                double nz = s.z + s.r.nextGaussian() * 0.08;
                if (Math.abs(nx - 0.5) < 3.0 && Math.abs(nz - 0.5) < 3.0) {
                    s.x = nx;
                    s.z = nz;
                }
            }
            s.sendMove(s.camYaw, s.camPitch, false);
            s.endTick();
            if (s.world.size() > 180) {
                s.world.clear();
                s.platform(4);
            }
        }
    }

    /** A free face, facing the eyes, of a nearby block: {x, y, z, face}. */
    static int[] chooseFace(Session s) {
        List<int[]> faces = new ArrayList<>();
        double ey = s.y + s.eyeHeight();
        for (long k : s.world) {
            int bx = (int) (k >> 38);
            int bz = (int) ((k << 26) >> 38);
            int by = (int) ((k << 52) >> 52);
            double cx = bx + 0.5;
            double cy = by + 0.5;
            double cz = bz + 0.5;
            if (Math.abs(cx - s.x) > 4 || Math.abs(cz - s.z) > 4 || Math.abs(cy - ey) > 4) {
                continue;
            }
            for (int f = 0; f < 6; f++) {
                int[] n = NORMAL[f];
                int px = bx + n[0];
                int py = by + n[1];
                int pz = bz + n[2];
                if (py > 69 || s.world.contains(key(px, py, pz)) || s.intersectsPlayer(px, py, pz)) {
                    continue;
                }
                double fx = cx + n[0] * 0.5 - s.x;
                double fy = cy + n[1] * 0.5 - ey;
                double fz = cz + n[2] * 0.5 - s.z;
                if (fx * n[0] + fy * n[1] + fz * n[2] >= -0.2) {
                    continue; // the face points away from the eyes
                }
                if (fx * fx + fy * fy + fz * fz > 16.0) {
                    continue;
                }
                faces.add(new int[]{bx, by, bz, f});
            }
        }
        return faces.isEmpty() ? null : faces.get(s.r.nextInt(faces.size()));
    }

    /**
     * Crouched backwards bridge: looks back and down (yaw ~0,
     * pitch ~80), walks towards -z up to the edge and clicks the north face of the
     * block it stands on.
     */
    static void sneakBridge(Session s, int ticks) {
        s.world.add(key(0, 63, 0));
        s.x = 0.5;
        s.z = 0.5;
        s.sneaking = true;
        s.camYaw = (float) (s.r.nextGaussian() * 3.0);
        s.camPitch = 80f;
        int k = 0;
        for (int t = 0; t < ticks; t++) {
            // the hand shakes a little, and the pitch is corrected if the crosshair slips off
            s.aim((float) (s.r.nextGaussian() * 2.0), 79f + (float) s.r.nextGaussian(), 0.3, 0.15);
            Hit h = s.pick(s.camYaw, s.camPitch);
            if (h != null && h.face == 2 && h.z == k) {
                s.useItemOn(h);
                s.swing();
                k--;
            }
            // crouched: slowly, and stops on the edge (0.3 past the corner)
            s.z = Math.max(s.z - (0.03 + s.r.nextDouble() * 0.03), k - 0.29);
            s.sendMove(s.camYaw, s.camPitch, false);
            s.endTick();
        }
    }

    /** Pillar from an exact block center looking straight down (spawn). */
    static void pillarCentre(Session s, int ticks) {
        s.world.add(key(0, 63, 0));
        s.x = 0.5;
        s.z = 0.5;
        s.camYaw = (float) Math.floor(s.r.nextDouble() * 4) * 90f;
        s.camPitch = 90f;
        double ground = 64.0;
        for (int t = 0; t < ticks; t++) {
            if (s.onGround && s.r.nextDouble() < 0.5) {
                s.onGround = false;
                s.vy = 0.42;
            }
            Hit h = s.pick(s.camYaw, s.camPitch);
            if (h != null && h.face == 1 && !s.onGround && s.y > ground + 1.05) {
                s.useItemOn(h);
                s.swing();
                ground += 1.0;
            }
            s.jumpPhysics(ground);
            s.sendMove(s.camYaw, s.camPitch, false);
            s.endTick();
            if (ground > 250) {
                break;
            }
        }
    }

    /**
     * Telly bridge: runs forward towards -z looking ahead; during a jump it
     * snaps back and down, clicks in the same tick and turns back.
     */
    static void tellyBridge(Session s, int ticks) {
        for (int i = 0; i < 3; i++) {
            s.world.add(key(0, 63, -i));
        }
        s.x = 0.5;
        s.z = -1.5;
        s.camYaw = 180f;
        s.camPitch = 15f;
        int edge = -2;
        int phase = 0;
        for (int t = 0; t < ticks; t++) {
            if (phase == 0) {
                s.aim(180f + (float) s.r.nextGaussian(), 15f, 0.5, 0.3);
                if (s.onGround && s.z < edge + 0.9) {
                    s.onGround = false;
                    s.vy = 0.42;
                    phase = 1;
                }
            } else if (phase == 1 && s.vy < 0.2) {
                // the snap turn: all in one tick
                float[] a = s.lookAt(0.5 + s.r.nextGaussian() * 0.1, 63.5 + s.r.nextGaussian() * 0.15, edge);
                s.aim(a[0], a[1], 1.0, 0.2);
                phase = 2;
            } else if (phase == 3) {
                s.aim(180f, 15f, 1.0, 0.5);
                phase = 0;
            }
            Hit h = s.pick(s.camYaw, s.camPitch);
            if (phase == 2) {
                if (h != null && h.face == 2 && h.z == edge) {
                    s.useItemOn(h);
                    s.swing();
                    edge--;
                }
                phase = 3;
            }
            s.z -= s.onGround ? 0.22 : 0.3;
            s.z = Math.max(s.z, edge - 0.29);
            s.jumpPhysics(64.0);
            s.sendMove(s.camYaw, s.camPitch, false);
            s.endTick();
        }
    }

    // ------------------------------------------------------------ the cheats

    /** The block to place in front (towards -z), clicking the north face of the one below. */
    static Hit bridgeTarget(Session s) {
        // like Wurst: the block under the feet is air (the feet are past the corner)
        if (s.z >= s.frontier) {
            return null;
        }
        Hit h = new Hit();
        h.x = 0;
        h.y = 63;
        h.z = s.frontier;
        h.face = 2;
        h.lx = 0.5;
        h.ly = 63.5;
        h.lz = s.frontier;
        return h;
    }

    /** Forward towards -z; with no block below it stops 0.29 past the corner (safewalk). */
    static void walkForward(Session s) {
        s.z = Math.max(s.z - 0.2, s.frontier - 0.29);
    }

    /** After a cheat click: if the block was placed, the row advances. */
    static void advance(Session s) {
        if (s.world.contains(key(0, 63, s.frontier - 1))) {
            s.frontier--;
        }
    }

    /** Wurst: fake Rot towards the face center, click, use in air, swing, real movement. */
    static void wurst(Session s, int ticks) {
        s.world.add(key(0, 63, 0));
        s.x = 0.5;
        s.z = 0.5;
        s.camYaw = 180f + (float) s.r.nextGaussian() * 20f;
        s.camPitch = 10f;
        for (int t = 0; t < ticks; t++) {
            s.aim(180f, 10f, 0.1, 0.5);
            Hit h = bridgeTarget(s);
            if (h != null) {
                float[] a = s.lookAt(h.lx, h.ly, h.lz);
                s.sendMove((float) wrap(a[0]), a[1], true);          // extra fake rotation
                s.useItemOn(h, 0.5f, 0.5f, 0.0f);                     // center of the face
                s.useItem();                                         // rightClickBlock: always the use too
                s.swing();
                advance(s);
            }
            walkForward(s);
            s.sendMove(s.camYaw, s.camPitch, false);
            s.endTick();
        }
    }

    /** Meteor (rotate + autoSwitch): movement with the fake rotation, then slot, click, swing, previous slot. */
    static void meteor(Session s, int ticks) {
        s.world.add(key(0, 63, 0));
        s.x = 0.5;
        s.z = 0.5;
        s.camYaw = 180f;
        s.camPitch = 10f;
        int hold = 0;
        float[] spoof = null;
        for (int t = 0; t < ticks; t++) {
            s.aim(180f, 10f, 0.1, 0.5);
            walkForward(s);
            Hit h = bridgeTarget(s);
            if (h != null) {
                spoof = s.lookAt(h.lx, h.ly, h.lz);
                hold = 4;
            }
            if (hold > 0 && spoof != null) {
                s.sendMove(s.camYaw + (float) wrap(spoof[0] - s.camYaw), spoof[1], false);
                hold--;
            } else {
                s.sendMove(s.camYaw, s.camPitch, false);
            }
            if (h != null) {
                s.slotChange(4);
                s.useItemOn(h, 0.5f, 0.5f, 0.0f);
                s.swing();
                s.slotChange(0);
                advance(s);
            }
            s.endTick();
        }
    }

    /** Raven (1.8 client via ViaRewind): center of the BLOCK, rotation sent after the click. */
    static void raven(Session s, int ticks) {
        s.world.add(key(0, 63, 0));
        s.x = 0.5;
        s.z = 0.5;
        s.camYaw = 180f;
        s.camPitch = 10f;
        for (int t = 0; t < ticks; t++) {
            Hit h = bridgeTarget(s);
            float yaw = s.camYaw;
            float pitch = s.camPitch;
            if (h != null) {
                s.useItemOn(h, 0.5f, 0.5f, 0.5f);
                s.swing();
                advance(s);
                float[] a = s.lookAt(h.lx, h.ly, h.lz);
                yaw = a[0];
                pitch = a[1];
            }
            walkForward(s);
            s.sendMove(yaw, pitch, true); // 1.8 sends a movement every tick
            s.endTick();
        }
    }

    /** LiquidBounce's Rotation.normalize: whole steps of the quantum from the rotation already sent. */
    static float lbNorm(Session s, float from, double to, boolean yaw) {
        double q = s.mouseFactor * 0.15;
        double diff = yaw ? wrap(to - from) : to - from;
        float out = from + (float) (Math.round(diff / q) * q);
        return yaw ? out : Math.max(-90f, Math.min(90f, out));
    }

    /**
     * The "Stabilized" point (StabilizedRotationTargetPositionFactory ->
     * NearestRotationTargetPositionFactory): on the north face of the block
     * (plane z = target.z), shrunk by 15% per side, the point closest
     * to the LINE of the look already sent. If the ray already pierces it, it is
     * that point: the rotation does not change.
     */
    static double[] stabilizedPoint(Session s, Hit target) {
        double[] d = view(s.sentYaw(), s.sentPitch());
        double ex = s.x;
        double ey = s.y + s.eyeHeight();
        double ez = s.z;
        double px = 0.5;
        double py = 63.5;
        if (Math.abs(d[2]) > 1.0e-6) {
            double t = (target.lz - ez) / d[2];
            if (t > 0.0) {
                px = ex + t * d[0];
                py = ey + t * d[1];
            }
        }
        px = Math.max(0.15, Math.min(0.85, px));
        py = Math.max(63.15, Math.min(63.85, py));
        return new double[]{px, py, target.lz};
    }

    /**
     * LiquidBounce Scaffold "Normal" (0.37 and 0.40, read from the bytecode of
     * the 0.37 in use): RotationManager.update runs at priority 1000 on
     * GameTickEvent and the scaffold (tickHandler, priority 0) AFTER it. So
     * in the tick: new rotation (Linear 180: reaches the point in one tick,
     * normalize in whole steps), click with the ray of THIS rotation,
     * swing (HideForClient sends the packet anyway), movement with the
     * same rotation, tick end. On the packets it is a human with a steady
     * hand: no signal distinguishes it (declared limit). Without a block
     * to place, the rotation stays for 5 ticks (TicksUntilReset) and then returns
     * to the view.
     *
     * @param telly Telly "Reverse": jumps at every block; on the ground it does not aim but
     *              sends yaw = round(yaw / 45) * 45 and pitch = max(45, pitch).
     *              It is godbridge's signal B.
     */
    static void liquidBounce(Session s, int ticks, boolean swing, boolean telly) {
        s.world.add(key(0, 63, 0));
        s.x = 0.5;
        s.z = 0.5;
        s.camYaw = 180f + (float) s.r.nextGaussian() * 15f;
        s.camPitch = 10f + (float) s.r.nextGaussian() * 8f;
        int idle = 99;
        for (int t = 0; t < ticks; t++) {
            // the view (mouse) of the human behind the bot
            s.aim(s.camYaw + (float) s.r.nextGaussian() * 2f, s.camPitch + (float) s.r.nextGaussian() * 1.5f, 0.3, 0.3);
            float ryaw;
            float rpitch;
            Hit target = bridgeTarget(s);
            boolean placed = false;
            if (telly && s.onGround) {
                // ScaffoldTellyFeature.doNotAim (airTicks == 0) -> REVERSE
                ryaw = lbNorm(s, s.sentYaw(), Math.round(s.camYaw / 45f) * 45.0, true);
                rpitch = lbNorm(s, s.sentPitch(), Math.max(45.0, s.camPitch), false);
                idle = 0;
            } else if (target != null) {
                double[] p = stabilizedPoint(s, target);
                float[] a = s.lookAt(p[0], p[1], p[2]);
                ryaw = lbNorm(s, s.sentYaw(), a[0], true);
                rpitch = lbNorm(s, s.sentPitch(), a[1], false);
                idle = 0;
                // the click with the rotation of THIS tick
                Hit h = s.pick(ryaw, rpitch);
                if (h != null && h.face == 2 && h.z == target.z) {
                    s.useItemOn(h);
                    if (swing) {
                        s.swing();
                    }
                    advance(s);
                    placed = true;
                }
            } else if (++idle > 5) {
                ryaw = s.camYaw;
                rpitch = s.camPitch;
            } else {
                ryaw = s.sentYaw();
                rpitch = s.sentPitch();
            }
            if (telly) {
                if (s.onGround) {
                    s.onGround = false;
                    s.vy = 0.42;
                }
                s.z -= 0.28;
                s.jumpPhysics(64.0);
            } else {
                walkForward(s);
            }
            s.sendMove(ryaw, rpitch, false);
            s.endTick();
        }
    }

    /** Injected client: no rotation, face center, no swing. */
    static void injected(Session s, int ticks) {
        s.world.add(key(0, 63, 0));
        s.x = 0.5;
        s.z = 0.5;
        s.camYaw = 180f;
        s.camPitch = 10f;
        for (int t = 0; t < ticks; t++) {
            s.aim(180f, 10f, 0.1, 0.5);
            Hit h = bridgeTarget(s);
            if (h != null) {
                s.useItemOn(h, 0.5f, 0.5f, 0.0f);
                advance(s);
            }
            walkForward(s);
            s.sendMove(s.camYaw, s.camPitch, false);
            s.endTick();
        }
    }

    /**
     * 0.12.1: the injected client above, which after each placement holds back the tick end for {@code hold} ticks
     * (then sends them all together). Before, after 4 ticks without a tick end, A and B gave up judging.
     */
    static void injectedHeldTickEnd(Session s, int ticks, int hold) {
        s.world.add(key(0, 63, 0));
        s.x = 0.5;
        s.z = 0.5;
        s.camYaw = 180f;
        s.camPitch = 10f;
        for (int t = 0; t < ticks; t++) {
            s.aim(180f, 10f, 0.1, 0.5);
            Hit h = bridgeTarget(s);
            if (h != null) {
                s.useItemOn(h, 0.3f, 0.7f, 0.0f); // any point on the face (not the center)
                s.swing();
                advance(s);
                s.holdTickEnds = hold;
            }
            walkForward(s);
            s.sendMove(s.camYaw, s.camPitch, false);
            s.endTick();
        }
    }

    // =====================================================================
    //  main
    // =====================================================================

    public static void main(String[] args) {
        PeStub.install();
        int sessions = args.length > 0 ? Integer.parseInt(args[0]) : 20;
        int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 60;
        int ticks = seconds * 20;

        Object[][] profiles = {
                {"umano: costruisce (1.21.11)", 774, (Profile) ScaffoldSim::builder, false},
                {"umano: costruisce (1.20 via ViaVersion)", 763, (Profile) ScaffoldSim::builder, false},
                {"umano: costruisce (1.8 via ViaRewind)", 47, (Profile) ScaffoldSim::builder, false},
                {"umano: ponte accovacciato all'indietro", 774, (Profile) ScaffoldSim::sneakBridge, false},
                {"umano: pilastro da un centro blocco, pitch 90", 774, (Profile) ScaffoldSim::pillarCentre, false},
                {"umano: telly bridge (giro e click nello stesso tick)", 774, (Profile) ScaffoldSim::tellyBridge, false},
                {"Wurst ScaffoldWalk", 774, (Profile) ScaffoldSim::wurst, true},
                {"Meteor Scaffold (rotate + autoSwitch)", 774, (Profile) ScaffoldSim::meteor, true},
                {"Raven (1.8 via ViaRewind)", 47, (Profile) ScaffoldSim::raven, true},
                {"LiquidBounce Normal (Stabilized, Linear 180: limite)", 774,
                        (Profile) (s, n) -> liquidBounce(s, n, true, false), true},
                {"LiquidBounce Normal + Telly Reverse (godbridge B)", 774,
                        (Profile) (s, n) -> liquidBounce(s, n, true, true), true},
                {"LiquidBounce senza swing (HideForServer)", 774,
                        (Profile) (s, n) -> liquidBounce(s, n, false, false), true},
                {"client iniettato (niente rotazione, niente swing)", 774, (Profile) ScaffoldSim::injected, true},
                {"client iniettato, fine del tick trattenuta 4 tick", 774,
                        (Profile) (s, n) -> injectedHeldTickEnd(s, n, 4), true},
        };

        System.out.printf(Locale.ROOT, "Scaffold: %d sessions of %d s per profile%n%n", sessions, seconds);
        System.out.printf(Locale.ROOT, "%-52s %10s %9s %10s  %s%n", "profile", "flagged", "blocks", "1st flag", "signals");
        int humanFlags = 0;
        for (Object[] p : profiles) {
            String name = (String) p[0];
            int protocol = (Integer) p[1];
            Profile profile = (Profile) p[2];
            boolean cheat = (Boolean) p[3];
            Result res = new Result();
            for (int i = 0; i < sessions; i++) {
                Clock.set(1_000_000L);
                Session s = new Session(name.hashCode() * 31L + i, protocol);
                profile.run(s, ticks);
                res.sessions++;
                res.placements += s.placements;
                if (s.flags > 0) {
                    res.flaggedSessions++;
                    res.firstFlagTicks += s.firstFlagTick;
                }
                for (Map.Entry<Character, Integer> e : s.signals.entrySet()) {
                    res.signals.merge(e.getKey(), e.getValue(), Integer::sum);
                }
            }
            if (!cheat) {
                humanFlags += res.flaggedSessions;
            }
            String first = res.flaggedSessions == 0 ? "-"
                    : String.format(Locale.ROOT, "%.1f s", res.firstFlagTicks / (double) res.flaggedSessions / 20.0);
            System.out.printf(Locale.ROOT, "%-52s %9.0f%% %9d %10s  %s%n", name,
                    100.0 * res.flaggedSessions / res.sessions, res.placements / res.sessions, first, res.signals);
        }
        System.out.println();
        System.out.println(humanFlags == 0 ? "HUMANS: NO SESSION FLAGGED"
                : "HUMANS FLAGGED: " + humanFlags + " sessions");
    }
}
