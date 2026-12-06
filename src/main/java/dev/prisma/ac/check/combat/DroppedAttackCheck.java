package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.CrawlPose;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.platform.BlockWorld;
import dev.prisma.ac.platform.Platform;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * CHECK - DroppedAttack.
 *
 * <h3>What the cheat does</h3>
 * HitSelect-style modules choose which clicks become hits: in the pause after a hit the module throws the attack
 * away and keeps the arm swing. The opponent only takes well-timed hits, and the autoclicker keeps clicking, so the
 * click checks see a normal hand.
 *
 * <h3>Why vanilla never does it</h3>
 * The vanilla client picks what is under the crosshair at the start of the tick and, when the pick is an entity in
 * reach, ALWAYS sends the attack (charged or not) and then the swing. A main-hand swing alone means the pick was not
 * an entity: air, a block (in survival that also sends START_DIGGING), or an item with its own reach.
 *
 * <h3>How it is measured</h3>
 * A main-hand swing with no attack, no digging, no use, no drop and no slot change in the same client tick, while
 * the crosshair is SURELY on a player: the ray from the eyes (both 1.62 and 1.27: a low ceiling forces the crouch
 * without the sneak key; 1.54 lies between them; crawling 0.4, all three near a pose change) enters the inner box
 * ({@code inset} inside the real one) of EVERY candidate position of the replica, within the reach minus
 * {@code reachMargin}. Then the server's world, on the main thread, traces the same rays with outline shapes: any
 * block before the target drops the case, and so does any block change along the ray in the last ping +
 * {@code changeMs}. Each case left raises the buffer by 1; a hit on a player lowers it by {@code reward}.
 *
 * <h3>Where the doubt lies</h3>
 * Every doubt (position, size, eye height, blocks) drops the case: the target's shape must have been stable for
 * ping + {@code shapeMs} (a spectator or riding target is never stable: vanilla cannot pick the first, and the
 * replica of the second follows a vehicle), a recent crouch counts as crouched, older clients use a 3-block reach.
 * Not judged: the aurabot and lure probes (their hits send no attack signal) and ping + 1 s after them; items with their own reach,
 * spears, light and scaffolding (their outline depends on the held item); attribute changes; pending client block
 * edits; mobs.
 *
 * <h3>What it does not catch, and known limits</h3>
 * A cheat that also drops the swing. Mods that refuse to hit friends produce the same signal (the alert says what was
 * seen, not why). A datapack piercing weapon on a non-spear item and catch-up server ticks are not modelled. A target
 * that strafes fast is mostly not judged: its candidate positions rarely share a point the ray surely enters.
 *
 * <h3>Bench</h3>
 * bancoAura, LA_HITSELECT (20 sessions of 120 s per network): 0% of the sessions at 15 ms, 15% at 60 ms, 30% at
 * 150 ms, 65% at 300 ms; every human profile 0. With a target that stops now and then ({@code -Daura.stops=0.3})
 * 3 sessions of 4 at 15 ms. bancoUnita: the lone swing, the hit, drop, use, off hand, spear, item reach, changing
 * size, spectator or riding target, block in the way, block changed on and off the ray, out of reach, edge of the box.
 */
public final class DroppedAttackCheck extends Check {

    /** Benches only: the world for the block ray, used synchronously instead of the platform's. */
    public static volatile BlockWorld testWorld;

    private static final int PENDING = 0;
    private static final int CLEAR = 1;
    private static final int BLOCKED = 2;
    /** Standing and crouching (scaled by the SCALE attribute); crawling see {@link CrawlPose}. */
    private static final double[] EYES = {1.62, 1.27};

    /** A swing on a target, waiting for the server's block ray. */
    private static final class Case {
        long at;
        int ping;
        String info;
        final List<int[]> cells = new ArrayList<>();
        volatile int result = PENDING;
    }

    private final ClientEntityView view;
    private final ArrayDeque<Case> cases = new ArrayDeque<>();

    // what happened in the current client tick
    private boolean mainSwing;
    private boolean otherAction;
    private boolean digStarted;
    private boolean moveSeen;
    private double eyeX;
    private double eyeY;
    private double eyeZ;

    private boolean digging;
    private long lastSlotTick = -1000L;
    private long probeSeenAt = -100000L;
    private long attrChangedAt = -100000L;
    private double lastScale = Double.NaN;
    private double lastRange = Double.NaN;

    public DroppedAttackCheck(PlayerData data, ClientEntityView view) {
        super(data, "Combat", "droppedattack");
        this.view = view;
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        switch (signal.getType()) {
            case SWING:
                if (signal.getValue() == 0) {
                    mainSwing = true;
                } else {
                    otherAction = true;
                }
                break;
            case ATTACK:
                otherAction = true;
                int id = signal.getValue();
                if (ClientEntityView.DIMENSIONS.containsKey(id) || view.isPlayer(id)) {
                    decreaseBuffer(setting("reward", 0.25));
                }
                break;
            case USE:
            case RELEASE_USE:
            case DROP:
                otherAction = true;
                break;
            case DIG_START:
                digging = true;
                digStarted = true;
                otherAction = true;
                break;
            case DIG_END:
                digging = false;
                otherAction = true;
                break;
            case SLOT_CHANGE:
                lastSlotTick = data.getClientTick();
                otherAction = true;
                break;
            case MOVE:
                // the pick starts from the position BEFORE this tick's movement
                if (!moveSeen) {
                    moveSeen = true;
                    eyeX = data.getLastX();
                    eyeY = data.getLastY();
                    eyeZ = data.getLastZ();
                }
                break;
            case TICK_END:
            case PACKET_TICK:
                endTick();
                break;
            default:
                break;
        }
    }

    private void endTick() {
        long now = dev.prisma.ac.util.Clock.millis();
        int ping = Math.max(0, data.getTransactionPing());
        if (!moveSeen) {
            eyeX = data.getLastX();
            eyeY = data.getLastY();
            eyeZ = data.getLastZ();
        }
        try {
            noteProbesAndAttributes(now);
            settle(now);
            if (mainSwing && !otherAction && !digging && judgeable(now, ping)) {
                judge(now, ping);
            }
        } finally {
            // an insta-break sends START only: digging ends with the first tick without swing or start
            if (!mainSwing && !digStarted) {
                digging = false;
            }
            mainSwing = false;
            otherAction = false;
            digStarted = false;
            moveSeen = false;
        }
    }

    private void noteProbesAndAttributes(long now) {
        Platform platform = Platform.get();
        boolean probe = data.getAuraBotCheck() != null && data.getAuraBotCheck().isTesting()
                || data.getLureCheck() != null && data.getLureCheck().getLureId() != Integer.MIN_VALUE
                || platform != null && platform.testBot(data.getUuid()) != null;
        if (probe) {
            probeSeenAt = now;
        }
        MovementContext c = data.getContext();
        if (c.attrScale != lastScale || c.attrEntityRange != lastRange) {
            lastScale = c.attrScale;
            lastRange = c.attrEntityRange;
            attrChangedAt = now;
        }
    }

    private boolean judgeable(long now, int ping) {
        if (!isEnabled() || !data.hasTickClock() || !data.isTickViewSettled() || !view.isAcking()) {
            return false;
        }
        if (data.isBedrockClient() || data.isLegacyCombatClient()) {
            return false;
        }
        if (data.recentlyTeleported() || data.isInVehicle() || data.canFlyLegitimately()
                || data.isGliding() || data.isInLiquid() || data.isSpectator()) {
            return false;
        }
        MovementContext c = data.getContext();
        // crawling is not a low pose: judged, with the eyes at 0.4 (CrawlPose). The pick under the
        // crosshair is the same in every pose.
        if (c.creative || c.riptiding || c.lowPose || c.usingItem) {
            return false;
        }
        if (data.getClientTick() - lastSlotTick <= (long) setting("slotTicks", 4.0)
                || now - c.heldItemChangedAt < ping + 300L) {
            return false;
        }
        if (c.itemReach != 0.0 || c.itemReachMargin != 0.0 || c.heldSpear || now - c.spearSeenAt <= ping + 500L) {
            return false;
        }
        String held = c.heldItemType == null ? "" : c.heldItemType;
        if (held.equals("LIGHT") || held.equals("SCAFFOLDING")) {
            return false;
        }
        long shapeMs = (long) setting("shapeMs", 300.0);
        if (now - probeSeenAt <= ping + 1000L || now - attrChangedAt <= ping + shapeMs) {
            return false;
        }
        if (data.getExactEngine() != null && data.getExactEngine().clientEdits().hasMaybe(now)) {
            return false;
        }
        return data.isInCombat((long) setting("combatWindow", 10000.0));
    }

    private void judge(long now, int ping) {
        MovementContext c = data.getContext();
        double scale = c.attrScale > 0.0 ? c.attrScale : 1.0;
        double range = c.attrEntityRange > 0.0 ? c.attrEntityRange : 3.0;
        if (!data.isModernClient()) {
            range = Math.min(range, 3.0);
        }
        double limit = range - setting("reachMargin", 0.1);
        double inset = setting("inset", 0.05);
        long shapeMs = (long) setting("shapeMs", 300.0);
        Vec2f rotation = data.getRotation();
        double[] look = HitboxMath.look(rotation.getX(), rotation.getY());

        double[] eyes = CrawlPose.eyes(data, new double[]{EYES[0] * scale, EYES[1] * scale}, scale);
        double[] dist = new double[eyes.length];
        java.util.Arrays.fill(dist, Double.MAX_VALUE);
        int target = Integer.MIN_VALUE;
        for (Map.Entry<Integer, List<double[]>> entry : view.candidates().entrySet()) {
            double[] d = ClientEntityView.DIMENSIONS.get(entry.getKey());
            if (d == null || d.length < 8 || now - (long) d[5] > 200L || !(d[4] > d[3] * 2.0)
                    || now - (long) d[6] <= ping + shapeMs) {
                continue;
            }
            double half = d[3] * 0.5 - inset;
            double height = now - (long) d[7] <= ping + shapeMs ? Math.min(d[4], d[3] * 2.5) : d[4];
            double[] far = new double[eyes.length];
            boolean certain = true;
            for (double[] b : entry.getValue()) {
                double cx = (b[0] + b[3]) * 0.5;
                double cz = (b[2] + b[5]) * 0.5;
                double[] core = {cx - half, b[1] + inset, cz - half, cx + half, b[1] + height - inset, cz + half};
                for (int e = 0; e < eyes.length && certain; e++) {
                    double t = HitRaycast.rayBoxEntry(eyeX, eyeY + eyes[e], eyeZ, look[0], look[1], look[2], core);
                    if (t < 0.0 || t > limit) {
                        certain = false;
                    } else {
                        far[e] = Math.max(far[e], t);
                    }
                }
                if (!certain) {
                    break;
                }
            }
            if (certain) {
                target = entry.getKey();
                for (int e = 0; e < eyes.length; e++) {
                    dist[e] = Math.min(dist[e], far[e] + 0.05);
                }
            }
        }
        if (target == Integer.MIN_VALUE) {
            return;
        }
        Case k = new Case();
        k.at = now;
        k.ping = ping;
        k.info = "A: " + Lang.t("swing sul bersaglio senza colpo, a ", "swing on the target without a hit, at ")
                + Math.round(dist[0] * 100.0) / 100.0 + Lang.t(" blocchi", " blocks");
        double[][] origins = new double[eyes.length][];
        for (int e = 0; e < eyes.length; e++) {
            origins[e] = new double[]{eyeX, eyeY + eyes[e], eyeZ};
            cells(origins[e], look, dist[e] + 0.1, k.cells);
        }
        BlockWorld bench = testWorld;
        if (bench != null) {
            k.result = trace(bench, origins, look, dist);
        } else {
            Platform platform = Platform.get();
            if (platform == null) {
                return;
            }
            java.util.UUID uuid = data.getUuid();
            platform.runSync(() -> {
                try {
                    BlockWorld world = platform.world(uuid);
                    k.result = world == null ? BLOCKED : trace(world, origins, look, dist);
                } catch (RuntimeException ex) {
                    k.result = BLOCKED;
                }
            });
        }
        cases.addLast(k);
        while (cases.size() > 8) {
            cases.pollFirst();
        }
    }

    private static int trace(BlockWorld world, double[][] origins, double[] look, double[] dist) {
        for (int e = 0; e < origins.length; e++) {
            double[] o = origins[e];
            if (world.rayTrace(o[0], o[1], o[2], look[0], look[1], look[2], dist[e], false) != null) {
                return BLOCKED;
            }
        }
        return CLEAR;
    }

    private void settle(long now) {
        long settleMs = (long) setting("settleMs", 150.0);
        long changeMs = (long) setting("changeMs", 300.0);
        Iterator<Case> it = cases.iterator();
        while (it.hasNext()) {
            Case k = it.next();
            if (now - k.at > 5000L) {
                it.remove();
                continue;
            }
            int result = k.result;
            if (result == PENDING || now - k.at < settleMs) {
                continue;
            }
            it.remove();
            if (result == BLOCKED) {
                continue;
            }
            long window = now - k.at + k.ping + changeMs;
            boolean changed = false;
            for (int[] cell : k.cells) {
                if (data.blockChangedRecently(cell[0], cell[1], cell[2], window)) {
                    changed = true;
                    break;
                }
            }
            if (changed) {
                data.debug("&7droppedattack: " + Lang.t("blocco cambiato lungo il raggio, caso scartato",
                        "block changed along the ray, case dropped"));
                continue;
            }
            increaseBuffer(1.0, setting("maxBuffer", 3.0), k.info);
        }
    }

    /** The block cells the ray crosses up to {@code length} (Amanatides-Woo). */
    static void cells(double[] o, double[] d, double length, List<int[]> out) {
        int x = (int) Math.floor(o[0]);
        int y = (int) Math.floor(o[1]);
        int z = (int) Math.floor(o[2]);
        int[] pos = {x, y, z};
        int[] step = new int[3];
        double[] tMax = new double[3];
        double[] tDelta = new double[3];
        for (int a = 0; a < 3; a++) {
            if (Math.abs(d[a]) < 1e-12) {
                step[a] = 0;
                tMax[a] = Double.MAX_VALUE;
                tDelta[a] = Double.MAX_VALUE;
            } else {
                step[a] = d[a] > 0 ? 1 : -1;
                double edge = d[a] > 0 ? pos[a] + 1.0 : pos[a];
                tMax[a] = (edge - o[a]) / d[a];
                tDelta[a] = Math.abs(1.0 / d[a]);
            }
        }
        out.add(new int[]{pos[0], pos[1], pos[2]});
        for (int guard = 0; guard < 64; guard++) {
            int a = tMax[0] < tMax[1] ? (tMax[0] < tMax[2] ? 0 : 2) : (tMax[1] < tMax[2] ? 1 : 2);
            if (tMax[a] > length) {
                return;
            }
            pos[a] += step[a];
            tMax[a] += tDelta[a];
            out.add(new int[]{pos[0], pos[1], pos[2]});
        }
    }
}
