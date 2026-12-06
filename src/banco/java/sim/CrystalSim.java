package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.combat.AutoAnchorCheck;
import dev.prisma.ac.data.AttackInfo;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.TickTape;
import dev.prisma.ac.data.TransactionTracker;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 0.12: bench for the AUTOCRYSTAL and AUTOANCHOR checks.
 *
 * <h3>Client (1.21.11 vanilla, faithful to the packet order)</h3>
 * Frames at 60-240 fps with jitter and stutters (lag). Every frame: READ (all the
 * packets that arrived, in order: PING -> PONG immediately, spawn/destroy of
 * entities, block changes), then 0..10 due ticks, then RENDER (the mouse turns
 * the view, render pick). In the tick: gameMode.tick (slot if changed) ->
 * pick (a single result per tick: crystal 2x2x2, full blocks, entity reach
 * 3.0, blocks 4.5) -> keys 1-9 (client side only) -> left clicks
 * (hit: slot, ATTACK, SWING; block: start digging + SWING; air: SWING) ->
 * right clicks (block: slot, USE_ITEM_ON with the real point of the ray, SWING if
 * the client predicts success; crystal: INTERACT_AT, INTERACT, USE_ITEM;
 * anchor: predicted charge, explosion without swing) -> held use every 4 ticks ->
 * continuous digging -> physics -> INPUT -> MOVEMENT -> TICK_END.
 *
 * <h3>Server</h3>
 * 20 TPS, one PING every tick. Packets go through the Netty glue (the
 * same as RotationListener, EntityTrackListener) on arrival; the main thread
 * effects (CrystalAnchorListener, crystal placement with the PING before and
 * after the spawn, hit on the crystal, anchors) at the tick boundary
 * or, in half of the sessions, right after the packet (main thread idle).
 *
 * <h3>Profiles</h3>
 * Humans: careful, double click, spam, Marlow's Crystal Optimizer, crystals
 * in the left hand; anchors normal, fast, glowstone only. Cheats: Argon
 * AutoCrystal (delay 0 and 1), Meteor CrystalAura (rotate off/on), fast break
 * during packet reading and on the network thread, ThunderHack ID predict,
 * Argon AnchorMacro (delay 0, 1, 2), Meteor AnchorAura (rotate off/on).
 *
 * Arguments: sessions per profile and network, seconds per session, filter on the
 * profile name (optional). "mini" = only the hand-written sequences.
 */
public final class CrystalSim {

    // =====================================================================
    //  Constants
    // =====================================================================

    static final int MAIN = TickTape.MAIN_HAND;
    static final int OFF = TickTape.OFF_HAND;
    static final int DOWN = 0, UP = 1, NORTH = 2, SOUTH = 3, WEST = 4, EAST = 5;
    /** The obsidian (in the floor) and the block the anchors go on. */
    static final int OX = 0, OY = 63, OZ = 2;
    static final int S_SWORD = 0, S_CRYSTAL = 1, S_ANCHOR = 2, S_GLOW = 3, S_TOTEM = 4;
    static final String[] HOTBAR = {"NETHERITE_SWORD", "END_CRYSTAL", "RESPAWN_ANCHOR", "GLOWSTONE",
            "TOTEM_OF_UNDYING", "AIR", "AIR", "AIR", "AIR"};
    static final int PROTOCOL = 774;
    static final int SUCCESS = 0, CONSUME = 1, PASS = 2, FAIL = 3;
    /** -Dcrystal.stall=none|net|frame: to figure out where the flags of other checks come from. */
    static final String STALL = System.getProperty("crystal.stall", "all");

    static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }

    static int[] rel(int x, int y, int z, int face) {
        switch (face) {
            case DOWN: return new int[]{x, y - 1, z};
            case UP: return new int[]{x, y + 1, z};
            case NORTH: return new int[]{x, y, z - 1};
            case SOUTH: return new int[]{x, y, z + 1};
            case WEST: return new int[]{x - 1, y, z};
            default: return new int[]{x + 1, y, z};
        }
    }

    static boolean overlap(double[] a, double[] b) {
        return a[0] < b[3] && a[3] > b[0] && a[1] < b[4] && a[4] > b[1] && a[2] < b[5] && a[5] > b[2];
    }

    static double[] crystalBox(double[] c) {
        return new double[]{c[0] - 1.0, c[1], c[2] - 1.0, c[0] + 1.0, c[1] + 2.0, c[2] + 1.0};
    }

    /** Ray entry into a box: {t, face}; face -1 = eyes inside. null if it does not enter. */
    static double[] rayBox(double ox, double oy, double oz, double dx, double dy, double dz, double[] b) {
        double tmin = Double.NEGATIVE_INFINITY;
        double tmax = Double.POSITIVE_INFINITY;
        int face = -1;
        double[] o = {ox, oy, oz};
        double[] d = {dx, dy, dz};
        for (int axis = 0; axis < 3; axis++) {
            double lo = b[axis];
            double hi = b[axis + 3];
            if (Math.abs(d[axis]) < 1.0e-12) {
                if (o[axis] < lo || o[axis] > hi) {
                    return null;
                }
                continue;
            }
            double t1 = (lo - o[axis]) / d[axis];
            double t2 = (hi - o[axis]) / d[axis];
            int f1;
            if (axis == 0) {
                f1 = d[axis] > 0 ? WEST : EAST;
            } else if (axis == 1) {
                f1 = d[axis] > 0 ? DOWN : UP;
            } else {
                f1 = d[axis] > 0 ? NORTH : SOUTH;
            }
            double near = Math.min(t1, t2);
            double far = Math.max(t1, t2);
            if (near > tmin) {
                tmin = near;
                face = f1;
            }
            tmax = Math.min(tmax, far);
        }
        if (tmax < tmin || tmax < 0) {
            return null;
        }
        if (tmin < 0) {
            return new double[]{0.0, -1};
        }
        return new double[]{tmin, face};
    }

    static float wrap(float a) {
        a %= 360f;
        if (a >= 180f) {
            a -= 360f;
        }
        if (a < -180f) {
            a += 360f;
        }
        return a;
    }

    /** yaw, pitch to look at (tx,ty,tz) from the eyes. */
    static float[] anglesTo(double ex, double ey, double ez, double tx, double ty, double tz) {
        double dx = tx - ex;
        double dy = ty - ey;
        double dz = tz - ez;
        return new float[]{(float) Math.toDegrees(Math.atan2(-dx, dz)),
                (float) Math.toDegrees(-Math.atan2(dy, Math.hypot(dx, dz)))};
    }

    static void attributes(PlayerData data) {
        MovementContext c = data.getContext();
        c.attributesKnown = true;
        c.attrSpeed = 0.1;
        c.attrJump = 0.42;
        c.attrGravityMin = 0.08;
        c.attrGravityMax = 0.08;
        c.attrStep = 0.6;
        c.attrSneak = 0.3;
        c.attrEntityRange = 3.0;
        c.attrBlockRange = 4.5;
        c.attrScale = 1.0;
    }

    // =====================================================================
    //  Packets
    // =====================================================================

    /** Server -> client packet. */
    static final class Down {
        static final int PING = 0, SPAWN = 1, DESTROY = 2, BLOCK = 3, TELEPORT = 4, ACK = 5;
        final int kind;
        int id;
        double x, y, z;
        boolean crystal;
        int bx, by, bz;
        /** Anchor charges, -1 = air. */
        int charges;
        long arrival;
        boolean nettySeen;

        Down(int kind) {
            this.kind = kind;
        }
    }

    /** Client -> server packet: name (for the trace) and glue to run on arrival. */
    static final class Up {
        final String name;
        final Consumer<Srv> act;

        Up(String name, Consumer<Srv> act) {
            this.name = name;
            this.act = act;
        }
    }

    // =====================================================================
    //  Server: the production glue, in the same order
    // =====================================================================

    static final class Srv {
        final PlayerData data;
        final boolean immediate;
        Consumer<Down> out = d -> { };
        /** Main thread queue (packet effects), in arrival order. */
        final List<Runnable> queue = new ArrayList<>();
        final Map<Integer, double[]> crystals = new LinkedHashMap<>();
        final Map<Long, int[]> anchors = new HashMap<>();
        final boolean obsidian;
        int nextEntityId = 1000;
        int slot;
        final String[] hotbar;
        final String offhand;
        double sx = 0.5, sy = 64.0, sz = 0.0;
        // statistics
        int spawned, broken, anchorsPlaced, charged, exploded;
        /** BlockChangedAck: the highest processed sequence and the last confirmed one. */
        int ackSeq = -1;
        int ackSent = -1;
        int cancelledPlace, cancelledAnchor, cancelledAttack;

        Srv(PlayerData data, boolean immediate, boolean obsidian, String[] hotbar, String offhand, int slot) {
            this.data = data;
            this.immediate = immediate;
            this.obsidian = obsidian;
            this.hotbar = hotbar;
            this.offhand = offhand;
            this.slot = slot;
        }

        private void main(Runnable r) {
            if (immediate) {
                r.run();
            } else {
                queue.add(r);
            }
        }

        void runQueue() {
            while (!queue.isEmpty()) {
                List<Runnable> copy = new ArrayList<>(queue);
                queue.clear();
                for (Runnable r : copy) {
                    r.run();
                }
            }
        }

        /** CrystalAnchorListener.tick (runTaskTimer every tick). */
        void tickMain() {
            data.getAutoCrystalCheck().tickMain();
            data.getAutoAnchorCheck().tickMain();
        }

        // ---------------------------------------------------- Netty, outgoing

        /** A PING going out (RotationListener.onPacketSend, PING branch). */
        void sendPing() {
            TransactionTracker tx = data.getTransactions();
            int id = tx.createForTest();
            tx.onPingSent(id);
            data.getBacktrackCheck().onPingSent(Clock.nanos());
            Down d = new Down(Down.PING);
            d.id = id;
            out.accept(d);
        }

        /** SPAWN_ENTITY sent (EntityTrackListener, MONITOR, + PING after sending if it is a crystal). */
        void sendSpawn(int id, boolean crystal, double x, double y, double z) {
            data.getAutoCrystalCheck().onEntitySpawn(id);
            if (crystal) {
                data.getAutoCrystalCheck().onCrystalSpawn(id, x, y, z);
            }
            Down d = new Down(Down.SPAWN);
            d.id = id;
            d.crystal = crystal;
            d.x = x;
            d.y = y;
            d.z = z;
            out.accept(d);
            if (crystal) {
                sendPing();
            }
        }

        /** DESTROY_ENTITIES sent (EntityTrackListener + RotationListener.trackEntityPacket). */
        void sendDestroy(int id) {
            int[] ids = {id};
            data.getEntityView().onDestroy(ids);
            data.getAutoCrystalCheck().onEntityDestroy(ids);
            data.onTrackedRemove(id);
            Down d = new Down(Down.DESTROY);
            d.id = id;
            out.accept(d);
        }

        /** BLOCK_CHANGE sent (RotationListener, markBlockChange). */
        void sendBlock(int x, int y, int z, int charges) {
            data.markBlockChange(x, y, z);
            Down d = new Down(Down.BLOCK);
            d.bx = x;
            d.by = y;
            d.bz = z;
            d.charges = charges;
            out.accept(d);
        }

        /** PLAYER_POSITION_AND_LOOK sent. */
        void sendTeleport(int id, double x, double y, double z) {
            data.setLastTeleport(Clock.millis());
            data.onTeleportSent(id);
            Down d = new Down(Down.TELEPORT);
            d.id = id;
            d.x = x;
            d.y = y;
            d.z = z;
            out.accept(d);
        }

        // ---------------------------------------------------- Netty, incoming

        void inPong(int id) {
            TransactionTracker tx = data.getTransactions();
            long seq = tx.onPong(id);
            if (seq >= 0L) {
                data.recordPongTick(seq);
                data.getTickTape().onPong();
                data.getAutoCrystalCheck().onPong(seq);
                data.getEntityView().onAck(seq);
                data.getBacktrackCheck().onAck(tx.ackedSentNanos());
                long newer = tx.outOfOrderAgainst();
                if (newer >= 0L) {
                    data.getBadPacketsCheck().onPongOutOfOrder(seq, newer);
                }
            }
        }

        void inTeleportConfirm(int id) {
            if (data.onTeleportConfirm(id)) {
                data.getTickTape().onTeleportConfirm();
            }
        }

        void inInput(float forward, float sideways, boolean jump, boolean shift) {
            MovementContext c = data.getContext();
            c.inputForward = forward;
            c.inputSideways = sideways;
            c.inputKnown = true;
            c.packetSneaking = shift;
            c.inputJump = jump;
            c.inputSprint = false;
            data.getInventoryCheck().onInput(forward, sideways, jump);
            data.getAutoArmorCheck().onInput(forward, sideways, jump);
        }

        void inSlot(int s) {
            data.onHeldItemMaybeChanged();
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SLOT_CHANGE, s));
            data.getTickTape().onSlotChange(s);
            main(() -> slot = s);
        }

        void inTickEnd() {
            if (data.isModernClient()) {
                data.onTickEnd();
            }
        }

        void inSwing(int hand) {
            data.getBreakCheck().onSwing();
            if (hand == MAIN) {
                data.onSwingPacket();
            }
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
            data.getTickTape().onSwing(hand);
        }

        void inUseItem(int hand) {
            data.onUseItemPacket();
            data.onTickAction();
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.USE, 0));
            data.getTickTape().onUseItem(hand);
        }

        void inUseOn(int x, int y, int z, int face, float cx, float cy, float cz, Boolean inside, int hand, int sequence) {
            data.onTickAction();
            int in = inside == null ? -1 : (inside ? 1 : 0);
            data.getScaffoldCheck().onPlacementPacket(face, cx, cy, cz, x, y, z, in);
            data.getBaritoneCheck().onBlockClick(x, y, z, face);
            data.getTickTape().onUseItemOn(x, y, z, face, cx, cy, cz, inside, hand, sequence);
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.USE, 0));
            main(() -> {
                ackSeq = Math.max(ackSeq, sequence);
                interact(x, y, z, face, hand, cx, cy, cz);
            });
        }

        /** Server tick end: BlockChangedAck (after the block changes of the same tick). */
        void sendAck() {
            if (ackSeq > ackSent) {
                ackSent = ackSeq;
                Down d = new Down(Down.ACK);
                d.id = ackSeq;
                out.accept(d);
            }
        }

        void inDigStart(int x, int y, int z, int face, int sequence) {
            main(() -> ackSeq = Math.max(ackSeq, sequence));
            data.onDigPacket("START_DIGGING");
            data.getBreakCheck().onDig("START_DIGGING", x, y, z);
            data.getNukerCheck().onDigPacket(x, y, z, face);
            data.getBaritoneCheck().onDigStart(x, y, z, face);
            data.getTickTape().onDig(TickTape.DIG_START);
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.DIG_START, 0));
        }

        void inDigAbort(int x, int y, int z) {
            data.onDigPacket("CANCELLED_DIGGING");
            data.getBreakCheck().onDig("CANCELLED_DIGGING", x, y, z);
            data.getTickTape().onDig(TickTape.DIG_OTHER);
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.DIG_END, 0));
        }

        /** INTERACT_ENTITY that is not a hit (INTERACT, INTERACT_AT). */
        void inInteract(int id) {
            data.onTickAction();
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.USE, 0));
            data.getTickTape().onInteract(false, id);
        }

        void inAttack(int id) {
            boolean cancel = data.getCriticalsCheck().onAttackPacket(id);
            if (data.getAutoCrystalCheck().onAttackPacket(id)) {
                cancel = true;
            }
            data.getTickTape().onInteract(true, id);
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, id));
            data.handleAttack(id);
            if (data.areAttacksBlocked()) {
                cancel = true;
            }
            if (cancel) {
                if (crystals.containsKey(id)) {
                    cancelledAttack++;
                }
                return;
            }
            main(() -> attackMain(id));
        }

        /** RotationListener.handleFlying. */
        void inMove(boolean hasPos, double x, double y, double z, boolean hasRot, float yaw, float pitch,
                    boolean ground, boolean collision) {
            try {
                data.setOnGround(ground);
                boolean duplicate = false;
                boolean samePosition = false;
                if (hasPos) {
                    samePosition = data.isSamePacketPosition(x, y, z);
                    if (hasRot) {
                        duplicate = data.isDuplicateMove(x, y, z, yaw, pitch);
                    }
                }
                data.handleTickPacket(duplicate || (samePosition && hasRot));
                if (duplicate) {
                    return;
                }
                if (!samePosition) {
                    data.countMovePacket();
                }
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                data.getTickTape().onMove(!hasPos && hasRot);
                if (hasRot) {
                    data.getContext().yaw = yaw;
                    data.getContext().pitch = pitch;
                    data.getContext().yawKnown = true;
                }
                if (hasPos && !samePosition) {
                    data.rememberPacketPosition(x, y, z);
                    data.handleMovement(y, x, z, ground, collision);
                }
                if (hasRot) {
                    data.rememberPacketRotation(yaw, pitch);
                    data.handleRotation(new Vec2f(yaw, pitch));
                }
            } finally {
                data.recordReplayTick();
            }
            if (hasPos) {
                main(() -> {
                    sx = x;
                    sy = y;
                    sz = z;
                });
            }
        }

        // ---------------------------------------------------------- main thread

        String blockAt(int x, int y, int z) {
            if (anchors.containsKey(key(x, y, z))) {
                return "RESPAWN_ANCHOR";
            }
            if (obsidian && x == OX && y == OY && z == OZ) {
                return "OBSIDIAN";
            }
            if (y <= 63 && y >= 55) {
                return "STONE";
            }
            return "AIR";
        }

        boolean crystalBlocked(int x, int y, int z) {
            double[] box = {x, y, z, x + 1.0, y + 2.0, z + 1.0};
            for (double[] c : crystals.values()) {
                if (overlap(crystalBox(c), box)) {
                    return true;
                }
            }
            return false;
        }

        /** CrystalAnchorListener.anchorKind (standing, outside the Nether). */
        int anchorKind(int x, int y, int z, int hand, String held) {
            int[] a = anchors.get(key(x, y, z));
            int charges = a[3];
            boolean glowstone = held.equals("GLOWSTONE");
            if (glowstone && charges < 4) {
                return AutoAnchorCheck.CHARGE;
            }
            if (hand != MAIN) {
                return AutoAnchorCheck.OTHER;
            }
            boolean offGlowstone = offhand.equals("GLOWSTONE");
            if (!glowstone && offGlowstone && charges < 4) {
                return AutoAnchorCheck.OTHER;
            }
            if (charges > 0) {
                return AutoAnchorCheck.EXPLODE;
            }
            return AutoAnchorCheck.OTHER;
        }

        /** PlayerInteractEvent RIGHT_CLICK_BLOCK: LOWEST, HIGHEST, then vanilla if not cancelled. */
        void interact(int x, int y, int z, int face, int hand, float cx, float cy, float cz) {
            TickTape tape = data.getTickTape();
            // CraftBukkit: getClickedPosition = (pos + cursor) - pos
            tape.beginInteraction(x, y, z, hand, new double[]{(x + (double) cx) - x, (y + (double) cy) - y,
                    (z + (double) cz) - z});
            String clicked = blockAt(x, y, z);
            String held = hand == MAIN ? hotbar[slot] : offhand;
            boolean cancel = false;
            if (clicked.equals("RESPAWN_ANCHOR")) {
                int kind = anchorKind(x, y, z, hand, held);
                TickTape.UseStamp stamp = tape.pollUseStamp(x, y, z, hand);
                cancel = data.getAutoAnchorCheck().onAnchorClick(stamp, kind, x, y, z);
                if (cancel) {
                    cancelledAnchor++;
                }
            } else if (held.equals("END_CRYSTAL") && (clicked.equals("OBSIDIAN") || clicked.equals("BEDROCK"))) {
                TickTape.UseStamp stamp = tape.pollUseStamp(x, y, z, hand);
                cancel = data.getAutoCrystalCheck().onPlaceClick(stamp, x, y, z);
                if (cancel) {
                    cancelledPlace++;
                }
            }
            // the anchor placement is judged by scaffold and airplace
            if (cancel) {
                return;
            }
            // ---- vanilla ----
            if (clicked.equals("RESPAWN_ANCHOR")) {
                long k = key(x, y, z);
                int[] a = anchors.get(k);
                if (held.equals("GLOWSTONE") && a[3] < 4) {
                    a[3]++;
                    charged++;
                    sendBlock(x, y, z, a[3]);
                    return;
                }
                if (hand == MAIN && offhand.equals("GLOWSTONE") && a[3] < 4) {
                    return;
                }
                if (hand == MAIN && a[3] > 0) {
                    anchors.remove(k);
                    exploded++;
                    sendBlock(x, y, z, -1);
                }
                return;
            }
            if (held.equals("END_CRYSTAL")) {
                if (!(clicked.equals("OBSIDIAN") || clicked.equals("BEDROCK"))) {
                    return;
                }
                if (!blockAt(x, y + 1, z).equals("AIR") || crystalBlocked(x, y + 1, z)) {
                    return;
                }
                int id = nextEntityId++;
                // EntityPlaceEvent MONITOR: PING right before the spawn, then the crystal itself
                sendPing();
                data.getAutoCrystalCheck().onCrystalPlaced(id, x, y, z);
                double[] c = {x + 0.5, y + 1.0, z + 0.5};
                crystals.put(id, c);
                spawned++;
                // addFreshEntity: the spawn goes out immediately to whoever tracks the chunk
                sendSpawn(id, true, c[0], c[1], c[2]);
                return;
            }
            if (held.equals("RESPAWN_ANCHOR") && !clicked.equals("AIR")) {
                int[] a = rel(x, y, z, face);
                if (blockAt(a[0], a[1], a[2]).equals("AIR") && !crystalBlocked(a[0], a[1], a[2])) {
                    anchors.put(key(a[0], a[1], a[2]), new int[]{a[0], a[1], a[2], 0});
                    anchorsPlaced++;
                    sendBlock(a[0], a[1], a[2], 0);
                }
            }
        }

        /** EntityDamageByEntityEvent on the crystal (WorldListener, crystal branch) and removal. */
        void attackMain(int id) {
            double[] c = crystals.get(id);
            if (c == null) {
                return;
            }
            double ex = sx;
            double ey = sy + 1.62;
            double ez = sz;
            double raw = Math.sqrt((c[0] - ex) * (c[0] - ex) + (c[1] - ey) * (c[1] - ey) + (c[2] - ez) * (c[2] - ez));
            double cx = Math.max(c[0] - 1.0, Math.min(ex, c[0] + 1.0));
            double cy = Math.max(c[1], Math.min(ey, c[1] + 2.0));
            double cz = Math.max(c[2] - 1.0, Math.min(ez, c[2] + 1.0));
            double best = Math.sqrt((cx - ex) * (cx - ex) + (cy - ey) * (cy - ey) + (cz - ez) * (cz - ez));
            data.handleAttackContext(new AttackInfo(best, raw, true, data.getTransactionPing(), "VISIBLE", ""));
            crystals.remove(id);
            broken++;
            sendDestroy(id);
        }
    }

    // =====================================================================
    //  Profiles
    // =====================================================================

    enum Profile {
        H_CAREFUL(true, true, "careful human (reaction 150-300 ms)"),
        H_DOUBLE(true, true, "human double click (right, left after 90+-25 ms)"),
        H_SPAM(true, true, "human spam (right held, left 10-18 CPS)"),
        H_MARLOW(true, true, "human spam + Marlow's Crystal Optimizer"),
        H_OFFHAND(true, true, "careful human, crystals in the left hand, sword"),
        H_ANCHOR(true, false, "human anchors (key then click)"),
        H_ANCHOR_FAST(true, false, "human anchors fast (key+click together 60%)"),
        H_ANCHOR_GLOW(true, false, "human anchors glowstone only (4 charges)"),
        ARGON_CRYSTAL_D0(false, true, "Argon AutoCrystal delay 0"),
        ARGON_CRYSTAL_D1(false, true, "Argon AutoCrystal delay 1"),
        METEOR_CRYSTAL(false, true, "Meteor CrystalAura rotate off"),
        METEOR_CRYSTAL_ROT(false, true, "Meteor CrystalAura rotate on"),
        FASTBREAK_DRAIN(false, true, "fast break during packet reading"),
        NETTY_BREAK(false, true, "hit from the network thread at the spawn"),
        THUNDER_IDPREDICT(false, true, "ThunderHack ID predict"),
        ARGON_ANCHOR_D0(false, false, "Argon AnchorMacro delay 0"),
        ARGON_ANCHOR_D1(false, false, "Argon AnchorMacro delay 1"),
        ARGON_ANCHOR_D2(false, false, "Argon AnchorMacro delay 2"),
        METEOR_ANCHOR(false, false, "Meteor AnchorAura rotate off"),
        METEOR_ANCHOR_ROT(false, false, "Meteor AnchorAura rotate on");

        final boolean human;
        final boolean crystal;
        final String label;

        Profile(boolean human, boolean crystal, String label) {
            this.human = human;
            this.crystal = crystal;
            this.label = label;
        }
    }

    static final class Result {
        final Map<String, Integer> letters = new TreeMap<>();
        final Map<String, Integer> other = new TreeMap<>();
        final List<String> samples = new ArrayList<>();
        final Map<String, String> otherInfo = new TreeMap<>();
        int crystals;
        int anchors;
        int cancelled;
        double seconds;
    }

    // =====================================================================
    //  Client hit result
    // =====================================================================

    static final class Hit {
        static final int MISS = 0, BLOCK = 1, ENTITY = 2;
        final int type;
        int x, y, z, face, id;
        double hx, hy, hz, dist;

        Hit(int type) {
            this.type = type;
        }
    }

    static final Hit MISS_HIT = new Hit(Hit.MISS);

    // =====================================================================
    //  Session: client, network, server
    // =====================================================================

    static final class Session {
        final Profile p;
        final Random rnd;
        final int lat;
        final int jit;
        final boolean crystalMode;
        final PlayerData data;
        final Srv srv;
        final World world;
        final Client phys;
        final Brain brain;
        final Result result = new Result();
        long now;

        // ---- network ----
        static final class Bundle {
            final long arrival;
            final List<Up> list;

            Bundle(long arrival, List<Up> list) {
                this.arrival = arrival;
                this.list = list;
            }
        }

        final ArrayDeque<Bundle> upQ = new ArrayDeque<>();
        final ArrayDeque<Down> downQ = new ArrayDeque<>();
        long lastUp, lastDown, upCacheT = -1, upCacheA, downCacheT = -1, downCacheA;
        long upStallAt, upStallEnd, downStallAt, downStallEnd;
        final ArrayDeque<String> trace = new ArrayDeque<>();

        // ---- client: the world as it sees it ----
        final Map<Integer, double[]> cCrystals = new LinkedHashMap<>();
        final Map<Integer, Long> hiddenUntil = new HashMap<>();
        final Set<Integer> cOthers = new HashSet<>();
        int maxKnownId;
        /** Anchors as the client shows them (with the predictions). */
        final Map<Long, int[]> cAnchors = new HashMap<>();
        /** Anchors as the server reported them, and the predictions awaiting confirmation (key -> sequence). */
        final Map<Long, int[]> sAnchors = new HashMap<>();
        final Map<Long, Integer> predicted = new HashMap<>();
        final String[] cHotbar;
        final String cOffhand;
        int selected;
        int lastSentSlot;
        // keys
        int attackClicks, useClicks;
        boolean attackDown, useDown;
        final int[] hotbarClicks = new int[9];
        int missTime, rightClickDelay, destroyDelay;
        boolean destroying;
        long destroyKey = Long.MIN_VALUE;
        int[] destroyPos;
        int seq;
        Hit hit = MISS_HIT;
        // movement sent
        double lsx, lsy, lsz;
        float lsYaw = Float.NaN, lsPitch = Float.NaN;
        boolean lsGround = true, lsColl;
        int posReminder = 20;
        float lastF = 99f, lastS = 99f;
        boolean lastJ;
        final boolean marlow;
        long nextTickAt, nextFrame, nextServerTick;
        List<Up> bundle = new ArrayList<>();
        long cNow;
        float spoofYaw = Float.NaN, spoofPitch;
        final double fps;
        long clientTicks;
        // arbitrary entities (items on the ground) for the ids
        final Map<Integer, Long> otherUntil = new HashMap<>();

        Session(Profile p, long seed, int lat, int jit) {
            this.p = p;
            this.rnd = new Random(seed);
            this.lat = lat;
            this.jit = jit;
            this.crystalMode = p.crystal;
            this.marlow = p == Profile.H_MARLOW;
            this.fps = 60 + rnd.nextInt(181);
            this.world = new World().floor(-30, 30, -30, 30, 63, "STONE");
            this.phys = new Client(world, 0.5 + rnd.nextDouble() - 0.5, 64.0, -0.2 + rnd.nextDouble() * 0.4);
            this.data = new PlayerData(new UUID(0xC7L, seed), "crystal");
            data.setEntityId(7);
            data.setClientProtocol(PROTOCOL);
            attributes(data);
            this.cHotbar = HOTBAR.clone();
            this.cOffhand = p == Profile.H_OFFHAND ? "END_CRYSTAL" : "TOTEM_OF_UNDYING";
            int startSlot = p.crystal ? (p == Profile.H_OFFHAND ? S_SWORD : S_CRYSTAL) : S_ANCHOR;
            if (p == Profile.METEOR_ANCHOR || p == Profile.METEOR_ANCHOR_ROT) {
                startSlot = S_SWORD;
            }
            this.selected = startSlot;
            this.lastSentSlot = startSlot;
            this.srv = new Srv(data, rnd.nextBoolean(), crystalMode, HOTBAR.clone(), cOffhand, startSlot);
            srv.sx = phys.x;
            srv.sy = phys.y;
            srv.sz = phys.z;
            srv.out = this::toClient;
            this.brain = Brain.create(p, this);
            float[] a = anglesTo(phys.x, phys.y + 1.62, phys.z, 0.5, 64.0, 2.5);
            phys.yaw = a[0];
            phys.pitch = a[1];
            Check.testSink = (check, info) -> {
                String n = check.getName();
                if (n.equals("autocrystal") || n.equals("autoanchor")) {
                    int colon = info.indexOf(':');
                    String letter = colon > 0 ? info.substring(0, colon) : "?";
                    result.letters.merge(n + " " + letter, 1, Integer::sum);
                    if (result.samples.size() < 2) {
                        StringBuilder sb = new StringBuilder(n + ": " + info + "\n      last packets (arrival ms, server tick):");
                        for (String t : trace) {
                            sb.append("\n        ").append(t);
                        }
                        result.samples.add(sb.toString());
                    }
                } else {
                    result.other.merge(n, 1, Integer::sum);
                    result.otherInfo.putIfAbsent(n, info);
                }
            };
        }

        // ------------------------------------------------------------- network

        private long delay() {
            return Math.max(1, lat - jit + rnd.nextInt(2 * jit + 1));
        }

        void flush(long t) {
            if (bundle.isEmpty()) {
                return;
            }
            long a;
            if (t == upCacheT) {
                a = upCacheA;
            } else {
                if (t >= upStallAt + 60_000L) {
                    upStallAt = t + (long) (-Math.log(1 - rnd.nextDouble()) * 40_000);
                    upStallEnd = upStallAt + 100 + rnd.nextInt(300);
                }
                a = t + delay();
                if (t >= upStallAt && t < upStallEnd && (STALL.equals("all") || STALL.equals("net"))) {
                    a = Math.max(a, upStallEnd + lat);
                }
                a = Math.max(a, lastUp);
                upCacheT = t;
                upCacheA = a;
            }
            lastUp = a;
            upQ.addLast(new Bundle(a, bundle));
            bundle = new ArrayList<>();
        }

        void toClient(Down d) {
            long t = now;
            long a;
            if (t == downCacheT) {
                a = downCacheA;
            } else {
                if (t >= downStallAt + 60_000L) {
                    downStallAt = t + (long) (-Math.log(1 - rnd.nextDouble()) * 40_000);
                    downStallEnd = downStallAt + 100 + rnd.nextInt(300);
                }
                a = t + delay();
                if (t >= downStallAt && t < downStallEnd && (STALL.equals("all") || STALL.equals("net"))) {
                    a = Math.max(a, downStallEnd + lat);
                }
                a = Math.max(a, lastDown);
                downCacheT = t;
                downCacheA = a;
            }
            lastDown = a;
            d.arrival = a;
            downQ.addLast(d);
        }

        void send(String name, Consumer<Srv> act) {
            bundle.add(new Up(name, act));
        }

        void processUp(Bundle b) {
            for (Up u : b.list) {
                trace.addLast(now + " t" + data.getClientTick() + " " + u.name);
                while (trace.size() > 36) {
                    trace.pollFirst();
                }
                u.act.accept(srv);
            }
        }

        // ------------------------------------------------------------- server

        void serverTick() {
            srv.runQueue();
            srv.tickMain();
            MovementContext ctx = data.getContext();
            String held = srv.hotbar[srv.slot];
            if (!held.equals(ctx.heldItemType)) {
                ctx.heldItemType = held;
                ctx.heldItemChangedAt = now;
            }
            Bench.sample(world, data, new double[]{srv.sx, srv.sy, srv.sz}, phys);
            // items on the ground and other entities: they consume ids
            if (rnd.nextDouble() < 0.012) {
                int id = srv.nextEntityId++;
                otherUntil.put(id, now + 2000 + rnd.nextInt(4000));
                srv.sendSpawn(id, false, 3.0, 64.0, 6.0);
            }
            if (!otherUntil.isEmpty()) {
                List<Integer> done = new ArrayList<>();
                for (Map.Entry<Integer, Long> e : otherUntil.entrySet()) {
                    if (now >= e.getValue()) {
                        done.add(e.getKey());
                    }
                }
                for (int id : done) {
                    otherUntil.remove(id);
                    srv.sendDestroy(id);
                }
            }
            srv.sendAck();
            srv.sendPing();
        }

        // ------------------------------------------------------------- client: view

        boolean hidden(int id) {
            Long until = hiddenUntil.get(id);
            return until != null && until > cNow;
        }

        String cBlockAt(int x, int y, int z) {
            if (cAnchors.containsKey(key(x, y, z))) {
                return "RESPAWN_ANCHOR";
            }
            if (crystalMode && x == OX && y == OY && z == OZ) {
                return "OBSIDIAN";
            }
            if (y <= 63 && y >= 55) {
                return "STONE";
            }
            return "AIR";
        }

        boolean cCrystalBlocked(int x, int y, int z) {
            double[] box = {x, y, z, x + 1.0, y + 2.0, z + 1.0};
            for (Map.Entry<Integer, double[]> e : cCrystals.entrySet()) {
                if (!hidden(e.getKey()) && overlap(crystalBox(e.getValue()), box)) {
                    return true;
                }
            }
            return false;
        }

        int visibleCrystal() {
            for (Integer id : cCrystals.keySet()) {
                if (!hidden(id)) {
                    return id;
                }
            }
            return -1;
        }

        int[] spotAnchor() {
            return cAnchors.get(key(OX, OY + 1, OZ));
        }

        Hit pick() {
            double ex = phys.x;
            double ey = phys.y + 1.62;
            double ez = phys.z;
            double[] l = phys.look();
            Hit block = null;
            double bt = 4.5;
            if (l[1] < -1.0e-9) {
                double t = (64.0 - ey) / l[1];
                if (t >= 0 && t <= bt) {
                    double hx = ex + t * l[0];
                    double hz = ez + t * l[2];
                    block = new Hit(Hit.BLOCK);
                    block.x = (int) Math.floor(hx);
                    block.y = 63;
                    block.z = (int) Math.floor(hz);
                    block.face = UP;
                    block.hx = hx;
                    block.hy = ey + t * l[1];
                    block.hz = hz;
                    block.dist = t;
                    bt = t;
                }
            }
            for (int[] a : cAnchors.values()) {
                double[] r = rayBox(ex, ey, ez, l[0], l[1], l[2], new double[]{a[0], a[1], a[2], a[0] + 1, a[1] + 1, a[2] + 1});
                if (r != null && r[1] >= 0 && r[0] < bt) {
                    block = new Hit(Hit.BLOCK);
                    block.x = a[0];
                    block.y = a[1];
                    block.z = a[2];
                    block.face = (int) r[1];
                    block.hx = ex + r[0] * l[0];
                    block.hy = ey + r[0] * l[1];
                    block.hz = ez + r[0] * l[2];
                    block.dist = r[0];
                    bt = r[0];
                }
            }
            double limit = bt;
            Hit ent = null;
            for (Map.Entry<Integer, double[]> e : cCrystals.entrySet()) {
                if (hidden(e.getKey())) {
                    continue;
                }
                double[] r = rayBox(ex, ey, ez, l[0], l[1], l[2], crystalBox(e.getValue()));
                if (r != null && r[0] < limit) {
                    ent = new Hit(Hit.ENTITY);
                    ent.id = e.getKey();
                    ent.dist = r[0];
                    limit = r[0];
                }
            }
            if (ent != null) {
                return ent.dist <= 3.0 ? ent : MISS_HIT;
            }
            return block != null ? block : MISS_HIT;
        }

        // ------------------------------------------------------------- client: actions

        void syncSlot() {
            if (selected != lastSentSlot) {
                lastSentSlot = selected;
                final int s = selected;
                send("SLOT " + s, srv -> srv.inSlot(s));
            }
        }

        void swing(int hand) {
            send(hand == MAIN ? "SWING" : "SWING(OFF)", srv -> srv.inSwing(hand));
        }

        /** Hit without syncing the slot (packet sent by hand by a cheat). */
        void rawAttack(int id) {
            send("ATTACK " + id, srv -> srv.inAttack(id));
        }

        /** MultiPlayerGameMode.attack (+ Marlow: hides the crystal and redoes the pick). */
        void gmAttack(int id) {
            syncSlot();
            rawAttack(id);
            if (marlow && cCrystals.containsKey(id)) {
                hiddenUntil.put(id, cNow + 1500);
                hit = pick();
            }
        }

        /** USE_ITEM_ON sent by hand (sequence, no slot, no prediction). */
        void rawUseOn(int x, int y, int z, int face, float cx, float cy, float cz, boolean inside, int hand) {
            final int s = ++seq;
            send("USE_ON " + x + "," + y + "," + z + " f" + face + " (" + cx + "," + cy + "," + cz + ")"
                    + (inside ? " inside" : "") + (hand == OFF ? " OFF" : ""),
                    srv -> srv.inUseOn(x, y, z, face, cx, cy, cz, inside, hand, s));
        }

        /** MultiPlayerGameMode.useItemOn: slot, packet, client prediction. */
        int gmUseItemOn(int hand, int x, int y, int z, int face, float cx, float cy, float cz, boolean inside) {
            syncSlot();
            rawUseOn(x, y, z, face, cx, cy, cz, inside, hand);
            return clientUseOn(hand, x, y, z, face);
        }

        int gmUseHit(int hand, Hit h) {
            return gmUseItemOn(hand, h.x, h.y, h.z, h.face, (float) (h.hx - h.x), (float) (h.hy - h.y),
                    (float) (h.hz - h.z), false);
        }

        /** What the client predicts (Block.useItemOn / Item.useOn, 1.21.11). */
        int clientUseOn(int hand, int x, int y, int z, int face) {
            String item = hand == MAIN ? cHotbar[selected] : cOffhand;
            String block = cBlockAt(x, y, z);
            if (block.equals("RESPAWN_ANCHOR")) {
                int[] a = cAnchors.get(key(x, y, z));
                if (item.equals("GLOWSTONE") && a[3] < 4) {
                    a[3]++;
                    predicted.put(key(x, y, z), seq);
                    return SUCCESS;
                }
                if (hand == MAIN && cOffhand.equals("GLOWSTONE") && a[3] < 4) {
                    return PASS;
                }
                if (hand == MAIN) {
                    return a[3] > 0 ? CONSUME : PASS;
                }
                return PASS;
            }
            if (item.equals("END_CRYSTAL")) {
                if (!block.equals("OBSIDIAN")) {
                    return FAIL;
                }
                if (!cBlockAt(x, y + 1, z).equals("AIR") || cCrystalBlocked(x, y + 1, z)) {
                    return FAIL;
                }
                return SUCCESS;
            }
            if (item.equals("RESPAWN_ANCHOR")) {
                if (block.equals("AIR")) {
                    return PASS;
                }
                int[] a = rel(x, y, z, face);
                if (!cBlockAt(a[0], a[1], a[2]).equals("AIR") || cCrystalBlocked(a[0], a[1], a[2])) {
                    return FAIL;
                }
                cAnchors.put(key(a[0], a[1], a[2]), new int[]{a[0], a[1], a[2], 0});
                predicted.put(key(a[0], a[1], a[2]), seq);
                return SUCCESS;
            }
            return PASS;
        }

        boolean startAttack() {
            if (missTime > 0) {
                return false;
            }
            if (hit.type == Hit.ENTITY) {
                gmAttack(hit.id);
            } else if (hit.type == Hit.BLOCK) {
                startDestroyBlock(hit.x, hit.y, hit.z, hit.face);
            } else {
                missTime = 10;
            }
            swing(MAIN);
            return false;
        }

        boolean startDestroyBlock(int x, int y, int z, int face) {
            long k = key(x, y, z);
            if (!destroying || destroyKey != k) {
                if (destroying) {
                    sendAbort();
                }
                ++seq;
                final int s = seq;
                send("DIG_START " + x + "," + y + "," + z, srv -> srv.inDigStart(x, y, z, face, s));
                destroying = true;
                destroyKey = k;
                destroyPos = new int[]{x, y, z};
            }
            return true;
        }

        void sendAbort() {
            final int[] d = destroyPos;
            send("DIG_ABORT", srv -> srv.inDigAbort(d[0], d[1], d[2]));
        }

        void stopDestroyBlock() {
            if (destroying) {
                sendAbort();
                destroying = false;
            }
        }

        boolean continueDestroyBlock(Hit h) {
            syncSlot();
            if (destroyDelay > 0) {
                destroyDelay--;
                return true;
            }
            if (destroyKey == key(h.x, h.y, h.z)) {
                return true;
            }
            return startDestroyBlock(h.x, h.y, h.z, h.face);
        }

        void continueAttack(boolean left) {
            if (!left) {
                missTime = 0;
            }
            if (missTime <= 0) {
                if (left && hit.type == Hit.BLOCK) {
                    if (continueDestroyBlock(hit)) {
                        swing(MAIN);
                    }
                } else {
                    stopDestroyBlock();
                }
            }
        }

        void startUseItem() {
            if (destroying) {
                return;
            }
            rightClickDelay = 4;
            for (int hand = MAIN; hand <= OFF; hand++) {
                String item = hand == MAIN ? cHotbar[selected] : cOffhand;
                if (hit.type == Hit.ENTITY) {
                    final int id = hit.id;
                    final int hd = hand;
                    syncSlot();
                    send("INTERACT_AT " + id, srv -> srv.inInteract(id));
                    send("INTERACT " + id, srv -> srv.inInteract(id));
                } else if (hit.type == Hit.BLOCK) {
                    int r = gmUseHit(hand, hit);
                    if (r == SUCCESS) {
                        swing(hand);
                        return;
                    }
                    if (r == CONSUME || r == FAIL) {
                        return;
                    }
                }
                if (!item.equals("AIR")) {
                    syncSlot();
                    ++seq;
                    final int hd = hand;
                    send(hand == MAIN ? "USE_ITEM" : "USE_ITEM(OFF)", srv -> srv.inUseItem(hd));
                }
            }
        }

        void sendInput(Client.Input in) {
            if (in.forward != lastF || in.strafe != lastS || in.jump != lastJ) {
                lastF = in.forward;
                lastS = in.strafe;
                lastJ = in.jump;
                final float f = in.forward;
                final float s = in.strafe;
                final boolean j = in.jump;
                send("INPUT", srv -> srv.inInput(f, s, j, false));
            }
        }

        void sendPosition() {
            posReminder++;
            double dx = phys.x - lsx;
            double dy = phys.y - lsy;
            double dz = phys.z - lsz;
            boolean pos = dx * dx + dy * dy + dz * dz > 4.0e-8 || posReminder >= 20;
            float yaw = Float.isNaN(spoofYaw) ? phys.yaw : spoofYaw;
            float pitch = Float.isNaN(spoofYaw) ? phys.pitch : spoofPitch;
            boolean rot = yaw != lsYaw || pitch != lsPitch;
            boolean ground = phys.onGround;
            boolean coll = phys.horizontalCollision;
            if (pos || rot || ground != lsGround || coll != lsColl) {
                final double x = phys.x;
                final double y = phys.y;
                final double z = phys.z;
                final boolean fp = pos;
                final boolean fr = rot;
                send(pos && rot ? "MOVE posrot" : pos ? "MOVE pos" : rot ? "MOVE rot" : "MOVE status",
                        srv -> srv.inMove(fp, x, y, z, fr, yaw, pitch, ground, coll));
            }
            if (pos) {
                lsx = phys.x;
                lsy = phys.y;
                lsz = phys.z;
                posReminder = 0;
            }
            if (rot) {
                lsYaw = yaw;
                lsPitch = pitch;
            }
            lsGround = ground;
            lsColl = coll;
        }

        // ------------------------------------------------------------- client: tick and frame

        void clientTick(long t) {
            clientTicks++;
            brain.tickHead(t);
            if (rightClickDelay > 0) {
                rightClickDelay--;
            }
            hit = pick();
            syncSlot();
            for (int i = 0; i < 9; i++) {
                if (hotbarClicks[i] > 0) {
                    hotbarClicks[i]--;
                    selected = i;
                }
            }
            boolean flag = false;
            while (attackClicks > 0) {
                attackClicks--;
                flag |= startAttack();
            }
            while (useClicks > 0) {
                useClicks--;
                startUseItem();
            }
            if (useDown && rightClickDelay == 0) {
                startUseItem();
            }
            continueAttack(!flag && attackDown);
            if (missTime > 0) {
                missTime--;
            }
            Client.Input in = brain.move(t);
            phys.tick(in);
            sendInput(in);
            brain.beforeMove(t);
            sendPosition();
            brain.afterMove(t);
            spoofYaw = Float.NaN;
            send("TICK_END", Srv::inTickEnd);
            flush(t);
        }

        void handleDown(Down d, long t) {
            switch (d.kind) {
                case Down.PING: {
                    final int id = d.id;
                    send("PONG", srv -> srv.inPong(id));
                    break;
                }
                case Down.SPAWN:
                    if (d.crystal) {
                        cCrystals.put(d.id, new double[]{d.x, d.y, d.z});
                    } else {
                        cOthers.add(d.id);
                    }
                    maxKnownId = Math.max(maxKnownId, d.id);
                    if (d.crystal) {
                        brain.onDrainSpawn(d.id, t);
                    }
                    break;
                case Down.DESTROY:
                    cCrystals.remove(d.id);
                    cOthers.remove(d.id);
                    hiddenUntil.remove(d.id);
                    break;
                case Down.BLOCK: {
                    long k = key(d.bx, d.by, d.bz);
                    if (d.charges < 0) {
                        sAnchors.remove(k);
                    } else {
                        sAnchors.put(k, new int[]{d.bx, d.by, d.bz, d.charges});
                    }
                    // BlockStatePredictionHandler: with a prediction in progress it applies after the confirmation
                    if (!predicted.containsKey(k)) {
                        applyServerAnchor(k);
                    }
                    break;
                }
                case Down.ACK: {
                    List<Long> done = new ArrayList<>();
                    for (Map.Entry<Long, Integer> e : predicted.entrySet()) {
                        if (e.getValue() <= d.id) {
                            done.add(e.getKey());
                        }
                    }
                    for (long k : done) {
                        predicted.remove(k);
                        applyServerAnchor(k);
                    }
                    break;
                }
                default:
                    break;
            }
        }

        void applyServerAnchor(long k) {
            int[] sv = sAnchors.get(k);
            if (sv == null) {
                cAnchors.remove(k);
            } else {
                cAnchors.put(k, sv.clone());
            }
        }

        void frame(long t) {
            cNow = t;
            brain.input(t);
            while (!downQ.isEmpty() && downQ.peekFirst().arrival <= t) {
                handleDown(downQ.pollFirst(), t);
            }
            flush(t);
            int n = 0;
            while (nextTickAt <= t && n < 10) {
                clientTick(t);
                nextTickAt += 50;
                n++;
            }
            while (nextTickAt <= t) {
                nextTickAt += 50;
            }
            brain.render(t);
            hit = pick();
            brain.observe(t);
        }

        long frameDuration() {
            double base = 1000.0 / fps;
            double d = base * (1.0 + 0.12 * rnd.nextGaussian());
            d = Math.max(2.0, Math.min(40.0, d));
            if (rnd.nextDouble() < 1.0 / (fps * 25.0) && (STALL.equals("all") || STALL.equals("frame"))) {
                d += 100 + rnd.nextInt(350);
            }
            return Math.max(1L, Math.round(d));
        }

        Result run(int seconds) {
            now = 1_000_000L;
            Clock.set(now);
            long end = now + seconds * 1000L;
            nextServerTick = now + rnd.nextInt(50);
            nextFrame = now + rnd.nextInt(8);
            nextTickAt = now + rnd.nextInt(50);
            upStallAt = now + 5000 + rnd.nextInt(30_000);
            upStallEnd = upStallAt + 100 + rnd.nextInt(300);
            downStallAt = now + 5000 + rnd.nextInt(30_000);
            downStallEnd = downStallAt + 100 + rnd.nextInt(300);
            boolean netty = brain.nettyHook();
            while (now < end) {
                long next = Math.min(nextFrame, nextServerTick);
                if (!upQ.isEmpty()) {
                    next = Math.min(next, upQ.peekFirst().arrival);
                }
                if (netty) {
                    for (Down d : downQ) {
                        if (!d.nettySeen) {
                            next = Math.min(next, d.arrival);
                            break;
                        }
                    }
                }
                now = Math.max(now, next);
                Clock.set(now);
                while (!upQ.isEmpty() && upQ.peekFirst().arrival <= now) {
                    processUp(upQ.pollFirst());
                }
                if (netty) {
                    for (Down d : downQ) {
                        if (d.arrival > now) {
                            break;
                        }
                        if (!d.nettySeen) {
                            d.nettySeen = true;
                            if (d.kind == Down.SPAWN && d.crystal) {
                                brain.onNettySpawn(d.id, now);
                            }
                        }
                    }
                    flush(now);
                }
                if (now >= nextServerTick) {
                    serverTick();
                    nextServerTick += 50;
                }
                if (now >= nextFrame) {
                    frame(now);
                    nextFrame = now + frameDuration();
                }
            }
            result.crystals = srv.spawned;
            result.anchors = srv.exploded;
            result.cancelled = srv.cancelledPlace + srv.cancelledAnchor + srv.cancelledAttack;
            result.seconds = seconds;
            return result;
        }
    }

    // =====================================================================
    //  Brains: humans and cheats
    // =====================================================================

    abstract static class Brain {
        static final int PL = 0, RL = 1, PR = 2, RR = 3, KEY = 4;
        final Session c;
        final Random rnd;
        final PriorityQueue<long[]> events = new PriorityQueue<>(
                Comparator.<long[]>comparingLong(e -> e[0]).thenComparingLong(e -> e[3]));
        long order;
        // aim
        double au, av, aw;
        long aimRedraw, nextGlance, glanceUntil;
        float glanceYaw, glancePitch;
        final double speed, noise, step;
        double accYaw, accPitch;
        long lastRender = -1;
        // movement
        float mf, ms;
        long moveUntil;

        Brain(Session c) {
            this.c = c;
            this.rnd = c.rnd;
            this.speed = 7 + rnd.nextDouble() * 8;
            this.noise = 0.04 + rnd.nextDouble() * 0.08;
            double s = 0.3 + rnd.nextDouble() * 0.4;
            double f = s * 0.6 + 0.2;
            this.step = f * f * f * 8.0 * 0.15;
            this.nextGlance = 1_000_000L + 3000 + rnd.nextInt(8000);
        }

        static Brain create(Profile p, Session c) {
            switch (p) {
                case H_CAREFUL: case H_OFFHAND: return new HumanCrystal(c, HumanCrystal.CAREFUL);
                case H_DOUBLE: return new HumanCrystal(c, HumanCrystal.DOUBLE);
                case H_SPAM: case H_MARLOW: return new HumanCrystal(c, HumanCrystal.SPAM);
                case FASTBREAK_DRAIN: return new HumanCrystal(c, HumanCrystal.FASTBREAK);
                case NETTY_BREAK: return new HumanCrystal(c, HumanCrystal.NETTY);
                case H_ANCHOR: return new HumanAnchor(c, HumanAnchor.NORMAL, -1);
                case H_ANCHOR_FAST: return new HumanAnchor(c, HumanAnchor.FAST, -1);
                case H_ANCHOR_GLOW: return new HumanAnchor(c, HumanAnchor.GLOW, -1);
                case ARGON_CRYSTAL_D0: return new ArgonCrystal(c, 0);
                case ARGON_CRYSTAL_D1: return new ArgonCrystal(c, 1);
                case METEOR_CRYSTAL: return new MeteorCrystal(c, false);
                case METEOR_CRYSTAL_ROT: return new MeteorCrystal(c, true);
                case THUNDER_IDPREDICT: return new Thunder(c);
                case ARGON_ANCHOR_D0: return new HumanAnchor(c, HumanAnchor.MACRO, 0);
                case ARGON_ANCHOR_D1: return new HumanAnchor(c, HumanAnchor.MACRO, 1);
                case ARGON_ANCHOR_D2: return new HumanAnchor(c, HumanAnchor.MACRO, 2);
                case METEOR_ANCHOR: return new MeteorAnchor(c, false);
                default: return new MeteorAnchor(c, true);
            }
        }

        // ---- input events (keys and mouse) ----
        void ev(long t, int type, int arg) {
            events.add(new long[]{t, type, arg, order++});
        }

        void clickL(long t) {
            ev(t, PL, 0);
            ev(t + 15 + rnd.nextInt(60), RL, 0);
        }

        void clickR(long t) {
            ev(t, PR, 0);
            ev(t + 30 + rnd.nextInt(70), RR, 0);
        }

        void key(long t, int slot) {
            ev(t, KEY, slot);
        }

        void input(long t) {
            while (!events.isEmpty() && events.peek()[0] <= t) {
                long[] e = events.poll();
                switch ((int) e[1]) {
                    case PL: c.attackClicks++; c.attackDown = true; break;
                    case RL: c.attackDown = false; break;
                    case PR: c.useClicks++; c.useDown = true; break;
                    case RR: c.useDown = false; break;
                    default: c.hotbarClicks[(int) e[2]]++; break;
                }
            }
        }

        // ---- aim ----
        /** The point the actor wants to look at. */
        abstract double[] aimPoint(long t);

        boolean glances() {
            return true;
        }

        void render(long t) {
            double dt = lastRender < 0 ? 0.016 : Math.min(0.1, (t - lastRender) / 1000.0);
            lastRender = t;
            if (t >= aimRedraw) {
                au = (rnd.nextDouble() - 0.5) * 0.7;
                av = (rnd.nextDouble() - 0.5) * 0.7;
                aw = (rnd.nextDouble() - 0.5) * 0.7;
                aimRedraw = t + 400 + rnd.nextInt(1100);
            }
            float wantYaw;
            float wantPitch;
            if (glances() && t >= nextGlance) {
                glanceUntil = t + 250 + rnd.nextInt(450);
                glanceYaw = c.phys.yaw + (rnd.nextBoolean() ? 1 : -1) * (40 + rnd.nextInt(80));
                glancePitch = -10 + rnd.nextInt(30);
                nextGlance = t + 4000 + rnd.nextInt(10000);
            }
            if (t < glanceUntil) {
                wantYaw = glanceYaw;
                wantPitch = glancePitch;
            } else {
                double[] tgt = aimPoint(t);
                float[] a = anglesTo(c.phys.x, c.phys.y + 1.62, c.phys.z, tgt[0], tgt[1], tgt[2]);
                wantYaw = a[0];
                wantPitch = a[1];
            }
            double k = 1 - Math.exp(-dt * speed);
            double ey = wrap(wantYaw - c.phys.yaw);
            double ep = wantPitch - c.phys.pitch;
            double sq = Math.sqrt(dt * 60.0);
            accYaw += (ey * k + rnd.nextGaussian() * noise * sq) / step;
            accPitch += (ep * k + rnd.nextGaussian() * noise * 0.7 * sq) / step;
            long cy = Math.round(accYaw);
            long cp = Math.round(accPitch);
            accYaw -= cy;
            accPitch -= cp;
            c.phys.yaw += (float) (cy * step);
            c.phys.pitch = Math.max(-90f, Math.min(90f, c.phys.pitch + (float) (cp * step)));
        }

        // ---- movement: strafe left and right, sometimes forward/backward and jump ----
        Client.Input move(long t) {
            if (t >= moveUntil) {
                int r = rnd.nextInt(4);
                ms = r == 0 ? -1f : r == 1 ? 1f : 0f;
                int q = rnd.nextInt(10);
                mf = q == 0 ? 1f : q == 1 ? -1f : 0f;
                moveUntil = t + 300 + rnd.nextInt(1200);
            }
            if (c.phys.x > 2.0) {
                ms = -1f;
            } else if (c.phys.x < -1.0) {
                ms = 1f;
            }
            if (c.phys.z > 0.3) {
                mf = -1f;
            } else if (c.phys.z < -1.2) {
                mf = 1f;
            }
            boolean jump = c.phys.onGround && rnd.nextDouble() < 0.004;
            return Client.Input.of(mf, ms, jump, false);
        }

        // ---- hooks ----
        void tickHead(long t) { }

        void beforeMove(long t) { }

        void afterMove(long t) { }

        void onDrainSpawn(int id, long t) { }

        boolean nettyHook() {
            return false;
        }

        void onNettySpawn(int id, long t) { }

        /** After the render: what the actor sees and what it decides. */
        void observe(long t) { }

        long react(int lo, int hi) {
            return lo + rnd.nextInt(hi - lo + 1);
        }
    }

    /** Humans with crystals (and the two "hit on spawn" cheats with human placement). */
    static final class HumanCrystal extends Brain {
        static final int CAREFUL = 0, DOUBLE = 1, SPAM = 2, FASTBREAK = 3, NETTY = 4;
        final int mode;
        int st;
        long tNext, deadline;
        long lNext, rNext;
        boolean rHeld;
        double cps;
        long cpsUntil;

        HumanCrystal(Session c, int mode) {
            super(c);
            this.mode = mode;
            this.tNext = 1_000_000L + 500 + rnd.nextInt(500);
            this.lNext = tNext;
            this.rNext = tNext;
        }

        @Override
        double[] aimPoint(long t) {
            return new double[]{OX + 0.5 + au, 64.0, OZ + 0.5 + av};
        }

        @Override
        void observe(long t) {
            switch (mode) {
                case DOUBLE:
                    if (t >= tNext) {
                        clickR(t);
                        clickL(t + Math.max(30, Math.round(90 + 25 * rnd.nextGaussian())));
                        tNext = t + 250 + rnd.nextInt(250);
                    }
                    return;
                case SPAM:
                    if (t >= rNext) {
                        if (rHeld) {
                            ev(t, RR, 0);
                            rNext = t + 50 + rnd.nextInt(250);
                        } else {
                            ev(t, PR, 0);
                            rNext = t + 800 + rnd.nextInt(2200);
                        }
                        rHeld = !rHeld;
                    }
                    if (t >= cpsUntil) {
                        cps = 10 + rnd.nextDouble() * 8;
                        cpsUntil = t + 1000 + rnd.nextInt(3000);
                    }
                    if (t >= lNext) {
                        ev(t, PL, 0);
                        ev(t + 15 + rnd.nextInt(35), RL, 0);
                        lNext = t + Math.round(1000.0 / cps * (0.75 + rnd.nextDouble() * 0.5));
                    }
                    return;
                default:
                    break;
            }
            int vis = c.visibleCrystal();
            switch (st) {
                case 0:
                    if (t >= tNext) {
                        clickR(t);
                        if (mode == CAREFUL && rnd.nextDouble() < 0.04) {
                            clickL(t + 100 + rnd.nextInt(150));
                        }
                        st = 1;
                        deadline = t + 900;
                    }
                    break;
                case 1:
                    if (vis >= 0) {
                        if (mode != DOUBLE) {
                            clickL(t + react(150, 300));
                        }
                        st = 2;
                        deadline = t + 1000;
                    } else if (t > deadline) {
                        st = 0;
                        tNext = t;
                    }
                    break;
                default:
                    if (vis < 0) {
                        st = 0;
                        tNext = t + react(100, 300);
                    } else if (t > deadline) {
                        if (mode != DOUBLE) {
                            clickL(t + react(50, 150));
                        }
                        deadline = t + 800;
                    }
                    break;
            }
        }

        @Override
        void onDrainSpawn(int id, long t) {
            if (mode == FASTBREAK) {
                c.gmAttack(id);
                c.swing(MAIN);
            }
        }

        @Override
        boolean nettyHook() {
            return mode == NETTY;
        }

        @Override
        void onNettySpawn(int id, long t) {
            c.rawAttack(id);
            c.swing(MAIN);
        }
    }

    /** Humans with anchors; MACRO = Argon AnchorMacro (the human places, the macro charges and detonates). */
    static final class HumanAnchor extends Brain {
        static final int NORMAL = 0, FAST = 1, GLOW = 2, MACRO = 3;
        final int mode;
        final int delay;
        int st;
        long tNext, deadline;
        int cool;
        int lastCharges;

        HumanAnchor(Session c, int mode, int delay) {
            super(c);
            this.mode = mode;
            this.delay = delay;
            this.tNext = 1_000_000L + 500 + rnd.nextInt(500);
        }

        @Override
        double[] aimPoint(long t) {
            if (c.spotAnchor() != null) {
                return new double[]{OX + 0.5 + au, 64.5 + aw * 0.9, OZ};
            }
            return new double[]{OX + 0.5 + au, 64.0, OZ + 0.5 + av};
        }

        @Override
        boolean glances() {
            return mode != MACRO;
        }

        private long step() {
            if (mode == FAST) {
                return react(60, 150);
            }
            if (mode == GLOW) {
                return react(90, 200);
            }
            return react(120, 300);
        }

        /** Key and click: 40-150 ms apart, or together (fast, 60%). */
        private void keyClick(long t, int slot) {
            long k = t;
            boolean needKey = c.selected != slot;
            if (needKey) {
                key(k, slot);
            }
            long click;
            if (!needKey) {
                click = t;
            } else if (mode == FAST) {
                click = rnd.nextDouble() < 0.6 ? k : k + react(20, 60);
            } else {
                click = k + react(40, 150);
            }
            clickR(click);
        }

        @Override
        void observe(long t) {
            int[] a = c.spotAnchor();
            switch (st) {
                case 0:
                    if (t >= tNext && a == null) {
                        keyClick(t, S_ANCHOR);
                        st = 1;
                        deadline = t + 900;
                    } else if (a != null && t >= tNext) {
                        st = mode == MACRO ? 5 : 2;
                        tNext = t + step();
                        deadline = t + 3000;
                    }
                    break;
                case 1:
                    if (a != null) {
                        st = mode == MACRO ? 5 : 2;
                        tNext = t + step();
                        deadline = t + 3000;
                    } else if (t > deadline) {
                        st = 0;
                        tNext = t;
                    }
                    break;
                case 2:
                    if (a == null) {
                        st = 0;
                        tNext = t + step();
                    } else if (t >= tNext) {
                        lastCharges = a[3];
                        if (mode == GLOW && a[3] >= 4) {
                            keyClick(t, S_GLOW);
                            st = 4;
                            deadline = t + 1200;
                        } else if (mode != GLOW && a[3] > 0) {
                            st = 3;
                            tNext = t;
                        } else {
                            keyClick(t, S_GLOW);
                            st = 6;
                            deadline = t + 900;
                        }
                    }
                    break;
                case 6:
                    if (a == null) {
                        st = 0;
                        tNext = t + step();
                    } else if (a[3] > lastCharges) {
                        st = mode == GLOW ? 2 : 3;
                        tNext = t + step();
                    } else if (t > deadline) {
                        st = 2;
                        tNext = t;
                    }
                    break;
                case 3:
                    if (a == null) {
                        st = 0;
                        tNext = t + step();
                    } else if (t >= tNext) {
                        keyClick(t, S_TOTEM);
                        st = 4;
                        deadline = t + 1200;
                    }
                    break;
                case 4:
                    if (a == null) {
                        st = 0;
                        tNext = t + step();
                    } else if (t > deadline) {
                        st = 2;
                        tNext = t;
                    }
                    break;
                default:
                    // MACRO: waits for the macro to detonate the anchor
                    if (a == null) {
                        st = 0;
                        tNext = t + react(150, 300);
                    }
                    break;
            }
        }

        /** Argon AnchorMacro: at the start of the tick, with the crosshair (render hit result) on the anchor. */
        @Override
        void tickHead(long t) {
            if (mode != MACRO) {
                return;
            }
            Hit h = c.hit;
            if (h.type != Hit.BLOCK || !c.cBlockAt(h.x, h.y, h.z).equals("RESPAWN_ANCHOR")) {
                return;
            }
            if (cool > 0) {
                cool--;
                return;
            }
            int[] a = c.cAnchors.get(CrystalSim.key(h.x, h.y, h.z));
            if (a[3] == 0) {
                c.selected = S_GLOW;
                if (c.gmUseHit(MAIN, h) == SUCCESS) {
                    c.swing(MAIN);
                }
                if (delay == 0) {
                    c.selected = S_TOTEM;
                    if (c.gmUseHit(MAIN, h) == SUCCESS) {
                        c.swing(MAIN);
                    }
                }
                cool = Math.max(0, delay - 1);
            } else {
                c.selected = S_TOTEM;
                if (c.gmUseHit(MAIN, h) == SUCCESS) {
                    c.swing(MAIN);
                }
                cool = Math.max(0, delay - 1);
            }
        }
    }

    /** Argon AutoCrystal: right button held, at the start of the tick with the render crosshair. */
    static final class ArgonCrystal extends Brain {
        final int delay;
        int cool;

        ArgonCrystal(Session c, int delay) {
            super(c);
            this.delay = delay;
            c.useDown = true;
        }

        @Override
        double[] aimPoint(long t) {
            return new double[]{OX + 0.5 + au, 64.0, OZ + 0.5 + av};
        }

        @Override
        boolean glances() {
            return false;
        }

        @Override
        void tickHead(long t) {
            if (cool > 0) {
                cool--;
                return;
            }
            Hit h = c.hit;
            if (h.type == Hit.ENTITY) {
                c.gmAttack(h.id);
                c.swing(MAIN);
                cool = delay;
            } else if (h.type == Hit.BLOCK && c.cBlockAt(h.x, h.y, h.z).equals("OBSIDIAN")) {
                if (c.gmUseHit(MAIN, h) == SUCCESS) {
                    c.swing(MAIN);
                }
                cool = delay;
            }
        }
    }

    /** Meteor CrystalAura (1.21.11): rotate off at the start of the tick, rotate on after the movement. */
    static final class MeteorCrystal extends Brain {
        final boolean rotate;
        final Map<Integer, Integer> attempts = new HashMap<>();
        int pendingBreak = -1;
        int action;
        int actionId;

        MeteorCrystal(Session c, boolean rotate) {
            super(c);
            this.rotate = rotate;
        }

        @Override
        double[] aimPoint(long t) {
            // looks at the enemy, not at the obsidian
            return new double[]{3.5 + au * 2, 65.3 + aw, 6.0 + av};
        }

        private int breakTarget() {
            if (pendingBreak >= 0 && c.cCrystals.containsKey(pendingBreak)) {
                return pendingBreak;
            }
            for (Integer id : c.cCrystals.keySet()) {
                if (attempts.getOrDefault(id, 0) < 2) {
                    return id;
                }
            }
            return -1;
        }

        private boolean spotFree(int justAttacked) {
            for (Integer id : c.cCrystals.keySet()) {
                if (id != justAttacked && attempts.getOrDefault(id, 0) == 0) {
                    return false;
                }
            }
            return true;
        }

        private void doBreak(int id) {
            c.rawAttack(id);
            c.swing(MAIN);
            attempts.merge(id, 1, Integer::sum);
            if (id == pendingBreak) {
                pendingBreak = -1;
            }
        }

        private void doPlace() {
            c.rawUseOn(OX, OY, OZ, UP, 0.5f, 1.0f, 0.5f, false, MAIN);
            c.swing(MAIN);
        }

        @Override
        void tickHead(long t) {
            int target = breakTarget();
            if (!rotate) {
                if (target >= 0) {
                    doBreak(target);
                }
                if (spotFree(target)) {
                    doPlace();
                }
                return;
            }
            action = 0;
            double ex = c.phys.x;
            double ey = c.phys.y + 1.62;
            double ez = c.phys.z;
            if (target >= 0) {
                double[] cr = c.cCrystals.get(target);
                float[] a = anglesTo(ex, ey, ez, cr[0], cr[1] + 1.0, cr[2]);
                c.spoofYaw = a[0];
                c.spoofPitch = a[1];
                action = 1;
                actionId = target;
            } else if (spotFree(-1)) {
                float[] a = anglesTo(ex, ey, ez, OX + 0.5, 64.0, OZ + 0.5);
                c.spoofYaw = a[0];
                c.spoofPitch = a[1];
                action = 2;
            }
        }

        @Override
        void afterMove(long t) {
            if (!rotate) {
                return;
            }
            if (action == 1) {
                doBreak(actionId);
            } else if (action == 2) {
                doPlace();
            }
            action = 0;
        }

        @Override
        void onDrainSpawn(int id, long t) {
            if (!rotate) {
                doBreak(id);
            } else {
                pendingBreak = id;
            }
        }
    }

    /** ThunderHack-Recode: places and immediately hits the next id (ID predict), at the start of the tick. */
    static final class Thunder extends Brain {
        long waitUntil;

        Thunder(Session c) {
            super(c);
        }

        @Override
        double[] aimPoint(long t) {
            return new double[]{3.5 + au * 2, 65.3 + aw, 6.0 + av};
        }

        @Override
        void tickHead(long t) {
            int vis = c.visibleCrystal();
            if (vis >= 0) {
                c.rawAttack(vis);
                c.swing(MAIN);
                waitUntil = 0;
                return;
            }
            if (t < waitUntil) {
                return;
            }
            float u = 0.2f + rnd.nextFloat() * 0.6f;
            float v = 0.2f + rnd.nextFloat() * 0.6f;
            c.rawUseOn(OX, OY, OZ, UP, u, 1.0f, v, false, MAIN);
            c.swing(MAIN);
            int predict = c.maxKnownId + 1;
            c.rawAttack(predict);
            c.swing(MAIN);
            waitUntil = t + 600;
        }
    }

    /** Meteor AnchorAura: places (face center), charges and detonates with swap and swap back. */
    static final class MeteorAnchor extends Brain {
        final boolean rotate;
        int placeCool;
        int wait;
        int action;

        MeteorAnchor(Session c, boolean rotate) {
            super(c);
            this.rotate = rotate;
        }

        @Override
        double[] aimPoint(long t) {
            return new double[]{3.5 + au * 2, 65.3 + aw, 6.0 + av};
        }

        private void swapUse(int slot, int x, int y, int z, float cx, float cy, float cz, boolean inside) {
            int prev = c.selected;
            c.selected = slot;
            c.syncSlot();
            c.gmUseItemOn(MAIN, x, y, z, UP, cx, cy, cz, inside);
            c.swing(MAIN);
            c.selected = prev;
            c.syncSlot();
        }

        private void perform(int act) {
            if (act == 1) {
                swapUse(S_ANCHOR, OX, OY, OZ, 0.5f, 1.0f, 0.5f, false);
                placeCool = 5;
                wait = 1;
            } else if (act == 2) {
                swapUse(S_GLOW, OX, OY + 1, OZ, 0.5f, 0.5f, 0.5f, true);
                wait = 1;
            } else if (act == 3) {
                swapUse(S_TOTEM, OX, OY + 1, OZ, 0.5f, 0.5f, 0.5f, true);
                c.cAnchors.remove(CrystalSim.key(OX, OY + 1, OZ));
            }
        }

        private int decide() {
            if (wait > 0) {
                wait--;
                return 0;
            }
            int[] a = c.spotAnchor();
            if (a == null) {
                if (placeCool > 0) {
                    placeCool--;
                    return 0;
                }
                return 1;
            }
            return a[3] == 0 ? 2 : 3;
        }

        @Override
        void tickHead(long t) {
            int act = decide();
            if (act == 0) {
                return;
            }
            if (!rotate) {
                perform(act);
                return;
            }
            float[] a = anglesTo(c.phys.x, c.phys.y + 1.62, c.phys.z, OX + 0.5, act == 1 ? 64.0 : 64.5, OZ + 0.5);
            c.spoofYaw = a[0];
            c.spoofPitch = a[1];
            action = act;
        }

        @Override
        void afterMove(long t) {
            if (rotate && action != 0) {
                perform(action);
                action = 0;
            }
        }
    }

    // =====================================================================
    //  Mini-suite: hand-written sequences, one per letter
    // =====================================================================

    static int miniSeed;

    static final class Mini {
        final PlayerData d;
        final Srv s;
        final List<String> flags = new ArrayList<>();
        final List<Integer> pend = new ArrayList<>();
        long t = 1_000_000L;
        float yaw, pitch;
        boolean wiggle;
        final double x = 0.5, y = 64.0, z = 0.0;
        int lastSpawn = -1;
        int spawns;
        int seq;

        Mini(int protocol, boolean crystalMode, String offhand, int slot, boolean immediate) {
            Clock.set(t);
            d = new PlayerData(new UUID(0x3A1L, ++miniSeed), "mini");
            d.setEntityId(7);
            d.setClientProtocol(protocol);
            attributes(d);
            Check.testSink = (c, i) -> flags.add(c.getName() + " " + i);
            s = new Srv(d, immediate, crystalMode, HOTBAR.clone(), offhand, slot);
            s.out = dn -> {
                if (dn.kind == Down.PING) {
                    pend.add(dn.id);
                }
                if (dn.kind == Down.SPAWN && dn.crystal) {
                    lastSpawn = dn.id;
                    spawns++;
                }
            };
            lookAt(0.5, 64.0, 2.5);
            s.inMove(true, x, y, z, true, yaw, pitch, true, false);
            s.inTickEnd();
            server();
            for (int i = 0; i < 3; i++) {
                tick(this::pong);
            }
        }

        void lookAt(double tx, double ty, double tz) {
            float[] a = anglesTo(x, y + 1.62, z, tx, ty, tz);
            yaw = a[0];
            pitch = a[1];
        }

        void pong() {
            for (int id : new ArrayList<>(pend)) {
                s.inPong(id);
            }
            pend.clear();
        }

        void pongFirst() {
            if (!pend.isEmpty()) {
                s.inPong(pend.remove(0));
            }
        }

        void move() {
            wiggle = !wiggle;
            s.inMove(false, 0, 0, 0, true, yaw + (wiggle ? 0.02f : -0.02f), pitch, true, false);
        }

        void end() {
            move();
            s.inTickEnd();
        }

        void server() {
            t += 50;
            Clock.set(t);
            s.runQueue();
            s.tickMain();
            s.sendPing();
        }

        void tick(Runnable... acts) {
            for (Runnable r : acts) {
                r.run();
            }
            end();
            server();
        }

        /** Tick with the movement BEFORE the actions (aura post). */
        void tickPost(Runnable... acts) {
            move();
            for (Runnable r : acts) {
                r.run();
            }
            s.inTickEnd();
            server();
        }

        Runnable use(int bx, int by, int bz, int face, float cx, float cy, float cz, boolean inside, int hand) {
            return () -> s.inUseOn(bx, by, bz, face, cx, cy, cz, inside, hand, ++seq);
        }

        Runnable obs() {
            return use(OX, OY, OZ, UP, 0.37f, 1.0f, 0.61f, false, MAIN);
        }

        Runnable anchorFace() {
            return use(OX, OY + 1, OZ, NORTH, 0.46f, 0.38f, 0.0f, false, MAIN);
        }

        Runnable swing(int hand) {
            return () -> s.inSwing(hand);
        }

        Runnable slot(int v) {
            return () -> s.inSlot(v);
        }

        Runnable attack(int id) {
            return () -> s.inAttack(id);
        }

        Runnable useItem(int hand) {
            // in vanilla, using an item in the air also consumes a sequence number
            return () -> {
                ++seq;
                s.inUseItem(hand);
            };
        }

        /** Empty left click on the obsidian: start digging, swing, and release. */
        Runnable stray() {
            return () -> {
                s.inDigStart(OX, OY, OZ, UP, ++seq);
                s.inSwing(MAIN);
                s.inDigAbort(OX, OY, OZ);
            };
        }

        /** Places with the given actions; if a crystal appears it sees it and breaks it like vanilla. */
        void cycle(Runnable... placeActs) {
            int before = spawns;
            tick(placeActs);
            if (spawns > before) {
                tick(this::pong);
                tick(this::pong, attack(lastSpawn), swing(MAIN));
            }
            tick(this::pong);
        }

        void placeAnchor() {
            tick(this::pong, slot(S_ANCHOR), use(OX, OY, OZ, UP, 0.42f, 1.0f, 0.57f, false, MAIN), swing(MAIN));
        }

        boolean flagged(String check, String letter) {
            for (String f : flags) {
                if (f.startsWith(check + " " + (letter == null ? "" : letter + ":"))) {
                    return true;
                }
            }
            return false;
        }

        String ours() {
            StringBuilder sb = new StringBuilder();
            for (String f : flags) {
                if (f.startsWith("autocrystal") || f.startsWith("autoanchor")) {
                    sb.append(sb.length() == 0 ? "" : " | ").append(f);
                }
            }
            return sb.toString();
        }

        String others() {
            Set<String> names = new TreeSet<>();
            for (String f : flags) {
                if (!f.startsWith("autocrystal") && !f.startsWith("autoanchor")) {
                    names.add(f.substring(0, f.indexOf(' ')));
                }
            }
            return names.toString();
        }
    }

    interface Case {
        void run(Mini m);
    }

    static int miniFailures;

    static void miniCase(String name, int protocol, boolean crystalMode, String offhand, int slot, boolean immediate,
                         String check, String letter, Case body) {
        Mini m = new Mini(protocol, crystalMode, offhand, slot, immediate);
        body.run(m);
        boolean ok;
        String got = m.ours();
        if (check == null) {
            ok = got.isEmpty();
        } else if (!check.startsWith("auto")) {
            ok = m.flagged(check, letter);
            got = got + (got.isEmpty() ? "" : " | ") + m.others();
        } else {
            ok = m.flagged(check, letter);
        }
        if (!ok) {
            miniFailures++;
        }
        String expect = check == null ? "no flag" : check + (letter == null ? "" : " " + letter);
        System.out.printf("%-6s %-66s expected: %-16s %s%s%n", ok ? "OK" : "ERROR", name, expect,
                got.isEmpty() ? "(no flag)" : got.length() > 150 ? got.substring(0, 150) + "..." : got,
                m.others().equals("[]") ? "" : "  others: " + m.others());
    }

    static void mini() {
        System.out.println();
        System.out.println("MINI-SUITE: packet sequences (vanilla = no flag, impossible = flag)");
        String totem = "TOTEM_OF_UNDYING";
        // ---------------- crystals ----------------
        miniCase("vanilla crystal: places, sees, hits (x6)", PROTOCOL, true, totem, S_CRYSTAL, false, null, null, m -> {
            for (int i = 0; i < 6; i++) {
                m.cycle(m::pong, m.obs(), m.swing(MAIN));
            }
        });
        miniCase("Marlow: ATTACK, SWING, USE, SWING in the same tick (x6)", PROTOCOL, true, totem, S_CRYSTAL, false,
                null, null, m -> {
                    m.tick(m::pong, m.obs(), m.swing(MAIN));
                    m.tick(m::pong);
                    for (int i = 0; i < 6; i++) {
                        m.tick(m::pong, m.attack(m.lastSpawn), m.swing(MAIN), m.obs(), m.swing(MAIN));
                        m.tick(m::pong);
                    }
                });
        miniCase("B: USE then ATTACK on the crystal in the same tick", PROTOCOL, true, totem, S_CRYSTAL, false,
                "autocrystal", "B", m -> {
                    m.tick(m::pong, m.obs(), m.swing(MAIN));
                    m.tick(m::pong);
                    for (int i = 0; i < 3; i++) {
                        m.tick(m::pong, m.obs(), m.swing(MAIN), m.attack(m.lastSpawn), m.swing(MAIN));
                    }
                });
        miniCase("C: ATTACK then PONG before the tick end", PROTOCOL, true, totem, S_CRYSTAL, false,
                "autocrystal", "C", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.tick(m::pong, m.obs(), m.swing(MAIN));
                        final int id = m.lastSpawn;
                        m.tick(m::pongFirst, m.attack(id), m.swing(MAIN), m::pong);
                        m.tick(m::pong);
                    }
                });
        miniCase("A: ATTACK before the PONG of the PING before the spawn", PROTOCOL, true, totem, S_CRYSTAL, false,
                "autocrystal", "A", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.tick(m::pong, m.obs(), m.swing(MAIN));
                        final int id = m.lastSpawn;
                        m.tick(m.attack(id), m.swing(MAIN));
                        m.tick(m::pong);
                        m.tick(m::pong, m.attack(id), m.swing(MAIN));
                        m.tick(m::pong);
                    }
                });
        miniCase("A: guessed id (USE, ATTACK id+1 in the same tick)", PROTOCOL, true, totem, S_CRYSTAL, false,
                "autocrystal", "A", m -> {
                    for (int i = 0; i < 3; i++) {
                        final int predict = m.s.nextEntityId;
                        m.tick(m::pong, m.obs(), m.swing(MAIN), m.attack(predict), m.swing(MAIN));
                        m.tick(m::pong);
                        m.tick(m::pong, m.attack(m.lastSpawn), m.swing(MAIN));
                        m.tick(m::pong);
                    }
                });
        miniCase("E: exact point at the center of the face", PROTOCOL, true, totem, S_CRYSTAL, false,
                "autocrystal", "E", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.cycle(m::pong, m.use(OX, OY, OZ, UP, 0.5f, 1.0f, 0.5f, false, MAIN), m.swing(MAIN));
                    }
                });
        miniCase("E: inside=true with the eyes far from the block", PROTOCOL, true, totem, S_CRYSTAL, false,
                "autocrystal", "E", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.cycle(m::pong, m.use(OX, OY, OZ, UP, 0.4f, 1.0f, 0.6f, true, MAIN), m.swing(MAIN));
                    }
                });
        miniCase("E: point outside the declared face", PROTOCOL, true, totem, S_CRYSTAL, false,
                "autocrystal", "E", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.cycle(m::pong, m.use(OX, OY, OZ, UP, 0.4f, 0.55f, 0.6f, false, MAIN), m.swing(MAIN));
                    }
                });
        miniCase("E: use, slot change, placement (sandwich)", PROTOCOL, true, totem, S_SWORD, false,
                "autocrystal", "E", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.cycle(m::pong, m.slot(S_SWORD), m.obs(), m.useItem(MAIN), m.slot(S_CRYSTAL), m.obs(),
                                m.swing(MAIN));
                    }
                });
        miniCase("E: slot restored after the placement (1.21.4+)", PROTOCOL, true, totem, S_SWORD, false,
                "autocrystal", "E", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.cycle(m::pong, m.slot(S_CRYSTAL), m.obs(), m.swing(MAIN), m.slot(S_SWORD));
                    }
                });
        miniCase("E: slot restored after the placement, immediate main thread", PROTOCOL, true, totem, S_SWORD, true,
                "autocrystal", "E", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.cycle(m::pong, m.slot(S_CRYSTAL), m.obs(), m.swing(MAIN), m.slot(S_SWORD));
                    }
                });
        miniCase("same slot after the click on 1.21.2 (possible with the pick): ok", 768, true, totem, S_SWORD, false,
                null, null, m -> {
                    for (int i = 0; i < 3; i++) {
                        m.cycle(m::pong, m.slot(S_CRYSTAL), m.obs(), m.swing(MAIN), m.slot(S_SWORD));
                    }
                });
        miniCase("two SLOTs before the click (wheel + key): ok", PROTOCOL, true, totem, S_SWORD, false,
                null, null, m -> {
                    for (int i = 0; i < 4; i++) {
                        m.cycle(m::pong, m.slot(S_TOTEM), m.slot(S_CRYSTAL), m.obs(), m.swing(MAIN));
                        m.tick(m::pong, m.slot(S_SWORD));
                    }
                });
        miniCase("C: placement after the movement packet", PROTOCOL, true, totem, S_CRYSTAL, false,
                "autocrystal", "C", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.pong();
                        m.tickPost(m.obs(), m.swing(MAIN));
                        m.tick(m::pong);
                        m.tick(m::pong, m.attack(m.lastSpawn), m.swing(MAIN));
                        m.tick(m::pong);
                    }
                });
        miniCase("teleport: confirmation, reply PosRot, then placement: ok", PROTOCOL, true, totem, S_CRYSTAL, false,
                null, null, m -> {
                    for (int i = 0; i < 3; i++) {
                        final int tp = 40 + i;
                        final double nz = -0.1 * (i + 1);
                        m.s.sendTeleport(tp, m.x, m.y, nz);
                        m.tick(m::pong, () -> m.s.inTeleportConfirm(tp),
                                () -> m.s.inMove(true, m.x, m.y, nz, true, m.yaw, m.pitch, true, false),
                                m.obs(), m.swing(MAIN));
                        m.tick(m::pong);
                        m.tick(m::pong, m.attack(m.lastSpawn), m.swing(MAIN));
                        m.tick(m::pong);
                    }
                });
        miniCase("crystals in the left hand: USE(sword), USE_ITEM, USE(OFF), SWING(OFF): ok", PROTOCOL, true, "END_CRYSTAL",
                S_SWORD, false, null, null, m -> {
                    for (int i = 0; i < 5; i++) {
                        m.cycle(m::pong, m.obs(), m.useItem(MAIN), m.use(OX, OY, OZ, UP, 0.37f, 1.0f, 0.61f, false, OFF),
                                m.swing(OFF));
                    }
                });
        miniCase("D: crystal hit while looking elsewhere (x6)", PROTOCOL, true, totem, S_CRYSTAL, false,
                "autocrystal", "D", m -> {
                    for (int i = 0; i < 6; i++) {
                        m.lookAt(0.5, 64.0, 2.5);
                        m.tick(m::pong, m.obs(), m.swing(MAIN));
                        m.lookAt(-6.0, 65.0, -3.0);
                        m.tick(m::pong);
                        m.tick(m::pong, m.attack(m.lastSpawn), m.swing(MAIN));
                        m.tick(m::pong);
                    }
                });
        miniCase("D: crystal placed while looking elsewhere (x6)", PROTOCOL, true, totem, S_CRYSTAL, false,
                "autocrystal", "D", m -> {
                    for (int i = 0; i < 6; i++) {
                        m.lookAt(-6.0, 65.0, -3.0);
                        m.tick(m::pong);
                        m.tick(m::pong, m.obs(), m.swing(MAIN));
                        m.lookAt(0.5, 64.0, 2.5);
                        m.tick(m::pong);
                        m.tick(m::pong, m.attack(m.lastSpawn), m.swing(MAIN));
                        m.tick(m::pong);
                    }
                });
        miniCase("F: bot, 30 crystals hit in the tick they appear, which shifts", PROTOCOL, true, totem,
                S_CRYSTAL, false, "autocrystal", "F", m -> {
                    for (int i = 0; i < 30; i++) {
                        m.tick(m::pong, m.obs(), m.swing(MAIN));
                        for (int k = 0; k < i % 3; k++) {
                            m.tick();
                        }
                        m.tick(m::pong, m.attack(m.lastSpawn), m.swing(MAIN));
                        m.tick(m::pong);
                    }
                });
        miniCase("F ok: 30 crystals hit 2-3 ticks after seeing them", PROTOCOL, true, totem, S_CRYSTAL, false,
                null, null, m -> {
                    for (int i = 0; i < 30; i++) {
                        m.tick(m::pong, m.obs(), m.swing(MAIN));
                        m.tick(m::pong);
                        m.tick(m::pong);
                        if (i % 2 == 0) {
                            m.tick(m::pong);
                        }
                        m.tick(m::pong, m.attack(m.lastSpawn), m.swing(MAIN));
                        m.tick(m::pong);
                    }
                });
        miniCase("F ok: human double click at 15 ms (left 1 tick after the right) x30", PROTOCOL, true, totem,
                S_CRYSTAL, false, null, null, m -> {
                    for (int i = 0; i < 30; i++) {
                        m.tick(m::pong, m.obs(), m.swing(MAIN));
                        m.tick(m::pong, m.attack(m.lastSpawn), m.swing(MAIN));
                        for (int k = 0; k < 3 + i % 4; k++) {
                            m.tick(m::pong);
                        }
                    }
                });
        miniCase("F ok: fixed delay of 2 ticks, appearance at 1 or 2 ticks (x30)", PROTOCOL, true, totem, S_CRYSTAL,
                false, null, null, m -> {
                    for (int i = 0; i < 30; i++) {
                        m.tick(m::pong, m.obs(), m.swing(MAIN));
                        if (i % 2 == 0) {
                            m.tick(m::pong);
                        } else {
                            m.tick();
                        }
                        m.tick(m::pong, m.attack(m.lastSpawn), m.swing(MAIN));
                        m.tick(m::pong);
                    }
                });
        miniCase("F ok: human spam (empty clicks until the tick before the placement) x30", PROTOCOL, true, totem,
                S_CRYSTAL, false, null, null, m -> {
                    for (int i = 0; i < 30; i++) {
                        m.tick(m::pong, m.stray());
                        m.tick(m::pong, m.obs(), m.swing(MAIN));
                        m.tick(m::pong, m.attack(m.lastSpawn), m.swing(MAIN));
                        m.tick(m::pong, m.stray());
                        m.tick(m::pong);
                    }
                });
        miniCase("C: hit on the crystal after the movement (post)", PROTOCOL, true, totem, S_CRYSTAL,
                false, "autocrystal", "C", m -> {
                    for (int i = 0; i < 4; i++) {
                        m.tick(m::pong, m.obs(), m.swing(MAIN));
                        m.tick(m::pong);
                        m.pong();
                        m.tickPost(m.attack(m.lastSpawn), m.swing(MAIN));
                        m.tick(m::pong);
                    }
                });
        miniCase("B: hit on the crystal followed by the LEFT-hand swing (Meteor)", PROTOCOL, true, totem,
                S_CRYSTAL, false, "autocrystal", "B", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.tick(m::pong, m.obs(), m.swing(MAIN));
                        m.tick(m::pong);
                        m.tick(m::pong, m.attack(m.lastSpawn), m.swing(OFF));
                        m.tick(m::pong);
                    }
                });
        miniCase("E: crystal with the left hand without the main hand first", PROTOCOL, true, "END_CRYSTAL", S_SWORD,
                false, "autocrystal", "E", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.cycle(m::pong, m.use(OX, OY, OZ, UP, 0.37f, 1.0f, 0.61f, false, OFF), m.swing(OFF));
                    }
                });
        miniCase("E: two different points in the same tick", PROTOCOL, true, totem, S_CRYSTAL, false,
                "autocrystal", "E", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.cycle(m::pong, m.use(OX, OY, OZ, UP, 0.37f, 1.0f, 0.61f, false, MAIN),
                                m.use(OX, OY, OZ, UP, 0.52f, 1.0f, 0.33f, false, MAIN), m.swing(MAIN));
                    }
                });
        miniCase("same point clicked twice in the same tick (double click): ok", PROTOCOL, true, totem,
                S_CRYSTAL, false, null, null, m -> {
                    for (int i = 0; i < 4; i++) {
                        m.cycle(m::pong, m.obs(), m.swing(MAIN), m.obs(), m.swing(MAIN));
                    }
                });
        miniCase("exact center looking straight down from the center of the block: ok", PROTOCOL, true, totem,
                S_CRYSTAL, false, null, null, m -> {
                    // standing at the center of the obsidian (teleport), pitch 90: the
                    // vanilla ray lands exactly at the center of the face
                    m.tick(m::pong, () -> m.s.inMove(true, OX + 0.5, OY + 1.0, OZ + 0.5, true, m.yaw, 90f,
                            true, false));
                    for (int i = 0; i < 4; i++) {
                        m.tick(m::pong, m.use(OX, OY, OZ, UP, 0.5f, 1.0f, 0.5f, false, MAIN));
                        m.tick(m::pong);
                    }
                });
        // ---------------- anchors ----------------
        miniCase("vanilla anchor: key and click in different ticks (x10)", PROTOCOL, false, totem, S_ANCHOR, false,
                null, null, m -> {
                    for (int i = 0; i < 10; i++) {
                        m.placeAnchor();
                        m.tick(m::pong, m.slot(S_GLOW));
                        m.tick(m::pong, m.anchorFace(), m.swing(MAIN));
                        m.tick(m::pong);
                        m.tick(m::pong, m.slot(S_TOTEM));
                        if (i % 2 == 0) {
                            m.tick(m::pong);
                        }
                        m.tick(m::pong, m.anchorFace());
                        m.tick(m::pong);
                    }
                });
        miniCase("vanilla anchor: key and click in the same tick, human rhythm (x10)", PROTOCOL, false, totem, S_ANCHOR,
                false, null, null, m -> {
                    for (int i = 0; i < 10; i++) {
                        m.placeAnchor();
                        m.tick(m::pong);
                        m.tick(m::pong, m.slot(S_GLOW), m.anchorFace(), m.swing(MAIN));
                        for (int k = 0; k < 2 + (i % 3); k++) {
                            m.tick(m::pong);
                        }
                        m.tick(m::pong, m.slot(S_TOTEM), m.anchorFace());
                        m.tick(m::pong);
                    }
                });
        miniCase("A: glow, charge, other slot, explode in the same tick", PROTOCOL, false, totem, S_ANCHOR, false,
                "autoanchor", "A", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.placeAnchor();
                        m.tick(m::pong, m.slot(S_GLOW), m.anchorFace(), m.swing(MAIN), m.slot(S_TOTEM), m.anchorFace());
                        m.tick(m::pong, m.anchorFace());
                        m.tick(m::pong);
                    }
                });
        miniCase("A: slot restored after the charge and after the explosion", PROTOCOL, false, totem, S_ANCHOR, false,
                "autoanchor", "A", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.placeAnchor();
                        m.tick(m::pong, m.slot(S_GLOW), m.anchorFace(), m.swing(MAIN), m.slot(S_SWORD));
                        m.tick(m::pong, m.slot(S_TOTEM), m.anchorFace(), m.swing(MAIN), m.slot(S_SWORD));
                        m.tick(m::pong);
                    }
                });
        miniCase("B: exact center with inside=true (Meteor)", PROTOCOL, false, totem, S_ANCHOR, false,
                "autoanchor", "B", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.placeAnchor();
                        m.tick(m::pong, m.slot(S_GLOW), m.use(OX, OY + 1, OZ, UP, 0.5f, 0.5f, 0.5f, true, MAIN),
                                m.swing(MAIN));
                        m.tick(m::pong, m.slot(S_TOTEM), m.use(OX, OY + 1, OZ, UP, 0.5f, 0.5f, 0.5f, true, MAIN));
                        m.tick(m::pong);
                    }
                });
        miniCase("B: inside=true far from the anchor", PROTOCOL, false, totem, S_ANCHOR, false,
                "autoanchor", "B", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.placeAnchor();
                        m.tick(m::pong, m.slot(S_GLOW), m.use(OX, OY + 1, OZ, NORTH, 0.3f, 0.7f, 0.0f, true, MAIN),
                                m.swing(MAIN));
                        m.tick(m::pong, m.slot(S_TOTEM), m.anchorFace());
                        m.tick(m::pong);
                    }
                });
        miniCase("C: click on the anchor after the movement", PROTOCOL, false, totem, S_ANCHOR, false,
                "autoanchor", "C", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.placeAnchor();
                        m.tick(m::pong, m.slot(S_GLOW));
                        m.pong();
                        m.tickPost(m.anchorFace(), m.swing(MAIN));
                        m.tick(m::pong, m.slot(S_TOTEM));
                        m.tick(m::pong, m.anchorFace());
                        m.tick(m::pong);
                    }
                });
        miniCase("C: PONG after the click on the anchor", PROTOCOL, false, totem, S_ANCHOR, false,
                "autoanchor", "C", m -> {
                    for (int i = 0; i < 3; i++) {
                        m.placeAnchor();
                        m.tick(m::pong, m.slot(S_GLOW));
                        m.tick(m.anchorFace(), m.swing(MAIN), m::pong);
                        m.tick(m::pong, m.slot(S_TOTEM));
                        m.tick(m::pong, m.anchorFace());
                        m.tick(m::pong);
                    }
                });
        miniCase("E: macro rhythm (swap+click, charge->explosion at 1 tick) x10", PROTOCOL, false, totem, S_ANCHOR,
                false, "autoanchor", "E", m -> {
                    for (int i = 0; i < 10; i++) {
                        m.placeAnchor();
                        m.tick(m::pong, m.slot(S_GLOW), m.anchorFace(), m.swing(MAIN));
                        m.tick(m::pong, m.slot(S_TOTEM), m.anchorFace());
                        m.tick(m::pong);
                    }
                });
        miniCase("glowstone x4 then explosion with the glowstone: ok", PROTOCOL, false, totem, S_ANCHOR, false,
                null, null, m -> {
                    for (int i = 0; i < 4; i++) {
                        m.placeAnchor();
                        m.tick(m::pong, m.slot(S_GLOW));
                        for (int k = 0; k < 4; k++) {
                            m.tick(m::pong, m.anchorFace(), m.swing(MAIN));
                            m.tick(m::pong);
                        }
                        m.tick(m::pong, m.anchorFace());
                        m.tick(m::pong);
                    }
                });
        miniCase("teleport + anchor charge: ok", PROTOCOL, false, totem, S_ANCHOR, false, null, null, m -> {
            for (int i = 0; i < 3; i++) {
                m.placeAnchor();
                m.tick(m::pong, m.slot(S_GLOW));
                final int tp = 70 + i;
                final double nz = -0.1 * (i + 1);
                m.s.sendTeleport(tp, m.x, m.y, nz);
                m.tick(m::pong, () -> m.s.inTeleportConfirm(tp),
                        () -> m.s.inMove(true, m.x, m.y, nz, true, m.yaw, m.pitch, true, false),
                        m.anchorFace(), m.swing(MAIN));
                m.tick(m::pong, m.slot(S_TOTEM));
                m.tick(m::pong, m.anchorFace());
                m.tick(m::pong);
            }
        });
        Check.testSink = null;
    }

    // =====================================================================
    //  Bench
    // =====================================================================

    static final int[][] NETS = {{15, 3}, {60, 20}, {150, 50}, {300, 120}};

    public static void main(String[] args) {
        PeStub.install();
        long started = System.currentTimeMillis();
        boolean onlyMini = args.length > 0 && args[0].equals("mini");
        int sessions = !onlyMini && args.length > 0 ? Integer.parseInt(args[0]) : 24;
        int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 150;
        String filter = args.length > 2 ? args[2] : null;
        int failures = 0;

        mini();
        failures += miniFailures;

        if (!onlyMini) {
            System.out.println();
            System.out.println("AUTOCRYSTAL / AUTOANCHOR - " + sessions + " sessions of " + seconds
                    + " s per profile and network (one-way ms +- jitter)");
            System.out.println("columns: % sessions flagged (autocrystal / autoanchor), flags per letter, crystals"
                    + " or anchors exploded per session, cancelled; [other checks: % sessions]");
            Map<Profile, int[]> caught = new LinkedHashMap<>();
            List<String> humanSamples = new ArrayList<>();
            Map<String, String> collateral = new TreeMap<>();
            for (int[] net : NETS) {
                System.out.printf("%n-- network %d+-%d ms --%n", net[0], net[1]);
                for (Profile p : Profile.values()) {
                    if (filter != null && !p.name().contains(filter)) {
                        continue;
                    }
                    int flaggedC = 0;
                    int flaggedA = 0;
                    Map<String, Integer> letters = new TreeMap<>();
                    Map<String, Integer> others = new TreeMap<>();
                    long crystals = 0;
                    long anchors = 0;
                    long cancelled = 0;
                    double secs = 0;
                    for (int s = 0; s < sessions; s++) {
                        long seed = 7919L * (s + 1) + net[0] * 131L + p.ordinal() * 1_000_003L;
                        Result r = new Session(p, seed, net[0], net[1]).run(seconds);
                        boolean fc = false;
                        boolean fa = false;
                        for (Map.Entry<String, Integer> e : r.letters.entrySet()) {
                            letters.merge(e.getKey(), e.getValue(), Integer::sum);
                            fc |= e.getKey().startsWith("autocrystal");
                            fa |= e.getKey().startsWith("autoanchor");
                        }
                        if (fc) {
                            flaggedC++;
                        }
                        if (fa) {
                            flaggedA++;
                        }
                        for (String k : r.other.keySet()) {
                            others.merge(k, 1, Integer::sum);
                            if (p.human) {
                                collateral.putIfAbsent(k, p + " network " + net[0] + ": " + r.otherInfo.get(k));
                            }
                        }
                        crystals += r.crystals;
                        anchors += r.anchors;
                        cancelled += r.cancelled;
                        secs += r.seconds;
                        if (p.human && (fc || fa) && humanSamples.size() < 6) {
                            humanSamples.add(p + " network " + net[0] + " session " + s + ":\n    "
                                    + String.join("\n    ", r.samples));
                        }
                    }
                    int[] cc = caught.computeIfAbsent(p, k -> new int[2]);
                    cc[0] += p.crystal ? flaggedC : flaggedA;
                    cc[1] += sessions;
                    boolean bad = p.human && (flaggedC > 0 || flaggedA > 0);
                    if (bad) {
                        failures++;
                    }
                    StringBuilder ot = new StringBuilder();
                    for (Map.Entry<String, Integer> e : others.entrySet()) {
                        ot.append(String.format(" %s=%d%%", e.getKey(), 100 * e.getValue() / sessions));
                    }
                    String hours = p.human ? String.format(" (%.2f h)", secs / 3600.0) : "";
                    System.out.printf("%-6s %-19s cry %3d%% anc %3d%%  %-44s %s %5.1f/s cancel. %d%s%s%n",
                            p.human ? (bad ? "ERROR" : "OK") : "", p, 100 * flaggedC / sessions, 100 * flaggedA / sessions,
                            letters.isEmpty() ? "-" : letters.toString().replace("autocrystal ", "C.")
                                    .replace("autoanchor ", "A."),
                            p.crystal ? "crystals" : "anchors", (double) (p.crystal ? crystals : anchors) / sessions,
                            cancelled, hours, ot.length() == 0 ? "" : "  [" + ot.toString().trim() + "]");
                }
            }
            System.out.println();
            System.out.println("CHEATS SUMMARY (sessions caught / total, all networks):");
            for (Map.Entry<Profile, int[]> e : caught.entrySet()) {
                if (e.getKey().human) {
                    continue;
                }
                System.out.printf("  %-19s %-42s %3d/%-3d %s%n", e.getKey(), e.getKey().label, e.getValue()[0],
                        e.getValue()[1], e.getValue()[0] * 10 >= e.getValue()[1] * 9 ? "" : "  <- NOT always caught");
            }
            if (!collateral.isEmpty()) {
                System.out.println();
                System.out.println("OTHER CHECKS ON HUMANS (informative, first example per check):");
                for (Map.Entry<String, String> e : collateral.entrySet()) {
                    System.out.println("  " + e.getKey() + ": " + e.getValue());
                }
            }
            if (!humanSamples.isEmpty()) {
                System.out.println();
                System.out.println("HUMANS FLAGGED (examples with the last packets):");
                for (String s : humanSamples) {
                    System.out.println("  " + s);
                }
            }
        }
        Check.testSink = null;
        Clock.release();
        System.out.printf("%n%s (%.1f s)%n", failures == 0 ? "CRYSTAL/ANCHOR: ALL OK" : "CRYSTAL/ANCHOR: " + failures
                + " ERRORS", (System.currentTimeMillis() - started) / 1000.0);
        System.exit(failures == 0 ? 0 : 1);
    }
}
