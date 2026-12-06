package dev.prisma.ac.data;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 0.12: the "tape" of the packets of one client tick.
 *
 * <h3>Why</h3>
 * Since 1.21.2 the client closes every tick with CLIENT_TICK_END, and within a
 * tick vanilla always sends the packets in the same order (verified on the
 * 1.21.11 client source, {@code Minecraft.tick()} and
 * {@code handleKeybinds()}):
 * <pre>
 *   [menu clicks, made between one tick and the next]
 *   [replies to the server's packets: PONG, teleport confirmation...]
 *   slot change (scroll wheel between one tick and the next)
 *   keys 1-9 (client side only), F, Q
 *   left clicks: hit + main hand swing, or dig start + swing
 *   right clicks: use on block (main, then off hand) / in the air / on an entity
 *   pressed keys, sprint, MOVEMENT
 *   CLIENT_TICK_END
 * </pre>
 * The crosshair target is computed ONCE per tick, before the keys. So, between
 * two tick ends, a legit client CANNOT:
 * <ul>
 *   <li>send an action AFTER the movement packet ("post" aura);</li>
 *   <li>send one of our PONGs after an action: the replies to PINGs are sent
 *       only in the phase where the client reads packets, BEFORE the tick;</li>
 *   <li>hit an entity after a use: left clicks come first;</li>
 *   <li>change slot after a use and then use/hit again; since 1.21.4
 *       not even the slot change alone after a use;</li>
 *   <li>click in menus, swap with the off hand (F) or drop (Q) after
 *       a hit or a use;</li>
 *   <li>click two different points (without a hit in between: the mods that
 *       optimize crystals redo the crosshair target after hitting one);</li>
 *   <li>use the off hand on a block without first trying the
 *       main hand on the same point;</li>
 *   <li>hit without sending the main hand swing right after;</li>
 *   <li>send a use on block with sequence number 0 (it starts from 1).</li>
 * </ul>
 *
 * <h3>What it does</h3>
 * It records the current window (Netty thread) and, for every click on a
 * block (PLAYER_BLOCK_PLACEMENT = USE_ITEM_ON), creates a {@link UseStamp}
 * with everything needed to judge it: what came before in the same tick
 * (fixed immediately) and what arrived after (completed until the end of the
 * tick, then the stamp "closes"). The main thread, on every right click on a
 * block, takes the stamp of THAT packet with {@link #beginInteraction}
 * (block, hand and clicked point); the other handlers of the same click
 * find it again with {@link #pollUseStamp}.
 *
 * Only native 1.21.2 - 1.21.11 clients have the exact boundary between ticks
 * and a verified order: for the others the stamps never close
 * ({@link UseStamp#isJudgeable()} false).
 *
 * THREADING: all the {@code on*} from the player's Netty thread; the stamps
 * can be read from any thread (volatile fields, closing publishes them).
 */
public final class TickTape {

    public static final int MAIN_HAND = 0;
    public static final int OFF_HAND = 1;

    /** 1.21.4: from here on the slot never changes after an action in the same tick. */
    public static final int PROTOCOL_1_21_4 = 769;
    /** 1.21.11: the last version whose packet order is verified on the source. */
    public static final int PROTOCOL_VERIFIED_MAX = 774;

    /** PLAYER_DIGGING types for {@link #onDig}. */
    public static final int DIG_OTHER = 0;
    public static final int DIG_START = 1;
    /** Swap with the off hand or dropping an item. */
    public static final int DIG_ITEM = 2;

    /** How many recent stamps are kept for the main thread, and for how long. */
    private static final int KEEP = 256;
    private static final long KEEP_MS = 3000L;
    private static final int NO_TARGET = Integer.MIN_VALUE;

    private final PlayerData data;
    private final AtomicLong ids = new AtomicLong();
    private final ConcurrentLinkedDeque<UseStamp> recent = new ConcurrentLinkedDeque<>();

    // ---- the current window (Netty only) ----
    private final List<UseStamp> open = new ArrayList<>(4);
    private int actions;
    private int moves;
    private boolean moved;
    private boolean teleportInWindow;
    private boolean expectTeleportReply;
    private int pendingRotationReplies;
    private long rotationReplyAt;
    private boolean used;
    private boolean attacked;
    private boolean slotChanged;
    /** In this window a use and AFTER it a slot change: the next use/hit is a "sandwich". */
    private boolean slotAfterUse;
    /** The slot at the start of the window (before the changes), -1 if unknown. */
    private int slotAtStart = -1;
    /** The current slot according to the packets (client and server), -1 if unknown. */
    private int slot = -1;
    private boolean swungMain;
    private boolean swungOff;
    private boolean digStarted;
    /** The last main hand click on a block, and what arrived after it. */
    private UseStamp lastMain;
    private int actionsAfterLastMain;
    private boolean mainUseItemAfterLastMain;
    /** The last click on a block after the last hit (the tick's crosshair target). */
    private UseStamp lastHit;
    /** The target of the last hit that is still waiting for the swing. */
    private int swingWait = NO_TARGET;

    public TickTape(PlayerData data) {
        this.data = data;
    }

    // =====================================================================
    //  Inputs (Netty thread)
    // =====================================================================

    /** The client's SET_CARRIED_ITEM. */
    public void onSlotChange(int newSlot) {
        breakSwingWait(false);
        actions++;
        actionsAfterLastMain++;
        if (used) {
            slotAfterUse = true;
        }
        for (UseStamp s : open) {
            s.slotAfter = true;
            if (newSlot == s.slotBefore && s.slotBefore >= 0 && s.slotBefore != s.slotAtClick) {
                s.swapBack = true;
            }
        }
        slotChanged = true;
        slot = newSlot;
    }

    /** The server changed the slot (outgoing HELD_ITEM_CHANGE): the client applies it. */
    public void onServerSlot(int newSlot) {
        slot = newSlot;
    }

    /** The server turned the view (outgoing PLAYER_ROTATION): the client replies with a rotation. */
    public void onServerRotation() {
        pendingRotationReplies = Math.min(4, pendingRotationReplies + 1);
        rotationReplyAt = dev.prisma.ac.util.Clock.millis();
    }

    /** (Valid) confirmation of a teleport: the movement that follows is the reply, not a tick. */
    public void onTeleportConfirm() {
        onTeleportConfirm(true);
    }

    /** 0.12.1: {@code replyFollows} false for 26.3+ clients (no PosRot reply after the confirmation). */
    public void onTeleportConfirm(boolean replyFollows) {
        teleportInWindow = true;
        expectTeleportReply = replyFollows;
    }

    /** A real movement packet (not a duplicate) with the position. */
    public void onMove() {
        onMove(false);
    }

    /**
     * A real movement packet (not a duplicate).
     *
     * @param rotationOnly rotation only, without position
     */
    public void onMove(boolean rotationOnly) {
        breakSwingWait(false);
        if (expectTeleportReply) {
            // The PosRot sent together with the confirmation, before the tick.
            expectTeleportReply = false;
            return;
        }
        if (pendingRotationReplies > 0 && rotationOnly && actions == 0
                && dev.prisma.ac.util.Clock.millis() - rotationReplyAt < 10_000L) {
            // The reply to the server's rotation, also before the tick.
            pendingRotationReplies--;
            return;
        }
        moves++;
        moved = true;
    }

    /** One of OUR PONGs. */
    public void onPong() {
        for (UseStamp s : open) {
            s.pongAfter = true;
        }
    }

    /** A click in a menu (CLICK_WINDOW): in vanilla it is sent only between one tick and the next. */
    public void onWindowClick() {
        afterActionItemMove();
    }

    /**
     * PLAYER_BLOCK_PLACEMENT (USE_ITEM_ON).
     *
     * @param inside {@code Boolean.TRUE}/{@code FALSE}, or null if the packet does not carry it
     */
    public UseStamp onUseItemOn(int x, int y, int z, int face, float cx, float cy, float cz,
                                Boolean inside, int hand, int sequence) {
        breakSwingWait(false);
        for (UseStamp s : open) {
            if (s.slotAfter) {
                s.actionAfterSlot = true;
            }
            if (s.hand == hand) {
                // another click of the same hand: what follows belongs to it
                s.superseded = true;
            }
        }
        UseStamp stamp = new UseStamp(ids.incrementAndGet(), x, y, z, face, cx, cy, cz,
                inside == null ? null : inside, hand, sequence);
        stamp.window = data.getClientTick();
        stamp.index = actions;
        stamp.arrivalMs = dev.prisma.ac.util.Clock.millis();
        stamp.rotationSeq = data.getRotationSeq();
        stamp.flyingSeq = data.getFlyingSeq();
        stamp.eyeBaseX = data.getLastX();
        stamp.eyeBaseY = data.getLastY();
        stamp.eyeBaseZ = data.getLastZ();
        dev.prisma.ac.math.Vec2f rotation = data.getRotation();
        stamp.preYaw = rotation.getX();
        stamp.prePitch = rotation.getY();
        stamp.slotBefore = slotAtStart;
        stamp.slotAtClick = slot;
        stamp.swapBefore = slotChanged;
        stamp.afterMove = moved;
        stamp.teleportBefore = teleportInWindow;
        stamp.afterUse = used;
        stamp.afterAttack = attacked;
        stamp.sandwich = slotAfterUse;
        int protocol = data.getClientProtocol();
        stamp.modern = data.supportsTickEnd() && protocol >= PlayerData.PROTOCOL_1_21_2
                && protocol <= PROTOCOL_VERIFIED_MAX;
        // Only one crosshair target per tick: same point, same face, same "inside".
        stamp.differentHit = lastHit != null && !lastHit.sameHit(stamp);
        lastHit = stamp;
        // The off hand only right after the main hand on the same point
        // (in between, at most the main hand's use in the air).
        if (hand == OFF_HAND) {
            boolean ok = lastMain != null && lastMain.sameHit(stamp)
                    && (actionsAfterLastMain == 0 || (actionsAfterLastMain == 1 && mainUseItemAfterLastMain));
            if (ok && sequence >= 0 && lastMain.sequence >= 0) {
                // right after the main hand (+1), or after its use in the air (+2)
                ok = sequence > lastMain.sequence && sequence <= lastMain.sequence + 2;
            }
            stamp.offWithoutMain = !ok;
        } else {
            lastMain = stamp;
            actionsAfterLastMain = -1;
            mainUseItemAfterLastMain = false;
        }
        actions++;
        actionsAfterLastMain++;
        used = true;
        if (stamp.modern) {
            if (open.size() >= 32) {
                open.remove(0);
            }
            open.add(stamp);
        }
        recent.addLast(stamp);
        prune(stamp.arrivalMs);
        return stamp;
    }

    /** USE_ITEM (use in the air), with the hand. */
    public void onUseItem(int hand) {
        breakSwingWait(false);
        for (UseStamp s : open) {
            if (s.hand == hand && !s.superseded) {
                s.useItemAfter = true;
            }
            if (s.slotAfter) {
                s.actionAfterSlot = true;
            }
        }
        actions++;
        actionsAfterLastMain++;
        if (hand == MAIN_HAND && actionsAfterLastMain == 1) {
            mainUseItemAfterLastMain = true;
        }
        used = true;
    }

    /** INTERACT_ENTITY without the id (old benches). */
    public void onInteract(boolean attack) {
        onInteract(attack, -1);
    }

    /** INTERACT_ENTITY: hit ({@code attack}) or right click on an entity. */
    public void onInteract(boolean attack, int entityId) {
        breakSwingWait(false);
        for (UseStamp s : open) {
            if (s.slotAfter) {
                s.actionAfterSlot = true;
            }
            if (attack) {
                s.attackAfter = true;
            }
        }
        actions++;
        actionsAfterLastMain++;
        if (attack) {
            attacked = true;
            // after a hit the crystal mods redo the crosshair target
            lastHit = null;
            swingWait = entityId;
        } else {
            used = true;
        }
    }

    /** ANIMATION, with the hand. */
    public void onSwing(int hand) {
        breakSwingWait(hand == MAIN_HAND);
        for (UseStamp s : open) {
            if (s.hand == hand) {
                s.swingAfter = true;
            }
        }
        actions++;
        actionsAfterLastMain++;
        if (hand == OFF_HAND) {
            swungOff = true;
        } else {
            swungMain = true;
        }
    }

    /** PLAYER_DIGGING: dig start or other (old benches). */
    public void onDig(boolean start) {
        onDig(start ? DIG_START : DIG_OTHER);
    }

    /** PLAYER_DIGGING: {@link #DIG_START}, {@link #DIG_ITEM} (F, Q) or other. */
    public void onDig(int kind) {
        breakSwingWait(false);
        if (kind == DIG_ITEM) {
            afterActionItemMove();
        }
        actions++;
        actionsAfterLastMain++;
        if (kind == DIG_START) {
            digStarted = true;
        }
    }

    /**
     * End of the client tick. Must be called BEFORE the tick counter
     * advances: the stamps of this window carry its number.
     */
    public void onTickEnd() {
        breakSwingWait(false);
        dev.prisma.ac.math.Vec2f rotation = data.getRotation();
        for (UseStamp s : open) {
            s.postYaw = rotation.getX();
            s.postPitch = rotation.getY();
            s.movesInWindow = moves;
            s.teleportInWindow = teleportInWindow;
            s.closed = true;
        }
        open.clear();
        actions = 0;
        moves = 0;
        moved = false;
        teleportInWindow = false;
        expectTeleportReply = false;
        used = false;
        attacked = false;
        slotChanged = false;
        slotAfterUse = false;
        slotAtStart = slot;
        swungMain = false;
        swungOff = false;
        digStarted = false;
        lastMain = null;
        lastHit = null;
    }

    /** Death, world change: the client starts over from scratch. */
    public void onRespawn() {
        slot = -1;
        slotAtStart = -1;
    }

    /** An item moved (menu, F, Q) after a hit or a use in the same tick. */
    private void afterActionItemMove() {
        if (!used && !attacked) {
            return;
        }
        for (UseStamp s : open) {
            s.inventoryAfter = true;
        }
        if (attacked) {
            data.getAutoCrystalCheck().onItemMoveAfterAttack();
        }
    }

    /** The hit that was waiting for the swing: did the right one arrive? */
    private void breakSwingWait(boolean mainSwing) {
        if (swingWait == NO_TARGET) {
            return;
        }
        int target = swingWait;
        swingWait = NO_TARGET;
        data.getAutoCrystalCheck().onAttackSwing(target, mainSwing);
    }

    // =====================================================================
    //  State of the current window (Netty thread, for the packet-time checks)
    // =====================================================================

    /** true if in this tick there has already been a use (block, air or entity). */
    public boolean usedThisTick() {
        return used;
    }

    /** true if in this tick a real movement has already arrived (excluding the replies to the server). */
    public boolean movedThisTick() {
        return moved;
    }

    /** true if in this tick there has already been a hit. */
    public boolean attackedThisTick() {
        return attacked;
    }

    /** true if in this tick a use was followed by a slot change. */
    public boolean slotAfterUseThisTick() {
        return slotAfterUse;
    }

    /** true if in this tick there is a left click that missed so far (swing or dig with neither a hit nor a use). */
    public boolean strayClickThisTick() {
        return digStarted || ((swungMain || swungOff) && !attacked && !used);
    }

    /** The current slot according to the packets, -1 if unknown. */
    public int currentSlot() {
        return slot;
    }

    // =====================================================================
    //  Main thread
    // =====================================================================

    /** The stamp of the click the server is processing right now. */
    private UseStamp current;

    /** Like {@link #beginInteraction(int, int, int, int, double[])} without the clicked point. */
    public UseStamp beginInteraction(int x, int y, int z, int hand) {
        return beginInteraction(x, y, z, hand, null);
    }

    /**
     * MAIN THREAD, on EVERY right click on a block (PlayerInteractEvent
     * RIGHT_CLICK_BLOCK, priority LOWEST). The server processes the packets in
     * order: the stamp of this click is the first one not yet delivered with
     * that block, that hand and (if known) that clicked point. The point
     * excludes the events without a packet (the ray CraftBukkit recasts for
     * a use in the air, events fired by plugins). From here until the next
     * click, {@link #pollUseStamp} returns it to anyone who asks for it during
     * the processing of the same packet.
     *
     * @param point the clicked point relative to the block (getClickedPosition), or null
     */
    public UseStamp beginInteraction(int x, int y, int z, int hand, double[] point) {
        UseStamp found = null;
        long now = dev.prisma.ac.util.Clock.millis();
        for (UseStamp s : recent) {
            if (s.delivered || now - s.arrivalMs > KEEP_MS
                    || s.x != x || s.y != y || s.z != z || s.hand != hand) {
                continue;
            }
            if (point != null && (Math.abs((float) point[0] - s.cursorX) > 1.0E-5
                    || Math.abs((float) point[1] - s.cursorY) > 1.0E-5
                    || Math.abs((float) point[2] - s.cursorZ) > 1.0E-5)) {
                continue;
            }
            s.delivered = true;
            found = s;
            break;
        }
        current = found;
        return found;
    }

    /**
     * MAIN THREAD: the stamp of the click on (x, y, z) with that hand that the
     * server is processing (the CLICKED block, not the placed one), taken
     * by {@link #beginInteraction}. null if there is none (click without a
     * packet, old client, stamp too old).
     */
    public UseStamp pollUseStamp(int x, int y, int z, int hand) {
        UseStamp c = current;
        if (c != null && c.x == x && c.y == y && c.z == z && c.hand == hand) {
            return c;
        }
        return null;
    }

    private void prune(long now) {
        while (recent.size() > KEEP) {
            recent.pollFirst();
        }
        UseStamp first;
        while ((first = recent.peekFirst()) != null && now - first.arrivalMs > KEEP_MS) {
            recent.pollFirst();
        }
    }

    // =====================================================================
    //  The stamp of a click on a block
    // =====================================================================

    public static final class UseStamp {
        // ---- from the packet ----
        private final long id;
        private final int x;
        private final int y;
        private final int z;
        private final int face;
        private final float cursorX;
        private final float cursorY;
        private final float cursorZ;
        private final Boolean inside;
        private final int hand;
        private final int sequence;

        // ---- fixed on arrival ----
        private volatile long window;
        private volatile int index;
        private volatile long arrivalMs;
        private volatile int rotationSeq;
        private volatile int flyingSeq;
        private volatile double eyeBaseX;
        private volatile double eyeBaseY;
        private volatile double eyeBaseZ;
        private volatile float preYaw;
        private volatile float prePitch;
        private volatile int slotBefore;
        private volatile int slotAtClick;
        private volatile boolean swapBefore;
        private volatile boolean afterMove;
        private volatile boolean teleportBefore;
        private volatile boolean afterUse;
        private volatile boolean afterAttack;
        private volatile boolean sandwich;
        private volatile boolean differentHit;
        private volatile boolean offWithoutMain;
        private volatile boolean modern;

        // ---- completed until the end of the tick ----
        private volatile boolean slotAfter;
        private volatile boolean swapBack;
        private volatile boolean actionAfterSlot;
        private volatile boolean attackAfter;
        private volatile boolean pongAfter;
        private volatile boolean swingAfter;
        private volatile boolean useItemAfter;
        private volatile boolean inventoryAfter;
        /** Netty only: after it, another click of the same hand in the same tick. */
        private boolean superseded;
        private volatile int movesInWindow;
        private volatile boolean teleportInWindow;
        private volatile float postYaw;
        private volatile float postPitch;
        private volatile boolean closed;

        /** Main thread only: already delivered to a click. */
        private boolean delivered;

        UseStamp(long id, int x, int y, int z, int face, float cx, float cy, float cz,
                 Boolean inside, int hand, int sequence) {
            this.id = id;
            this.x = x;
            this.y = y;
            this.z = z;
            this.face = face;
            this.cursorX = cx;
            this.cursorY = cy;
            this.cursorZ = cz;
            this.inside = inside;
            this.hand = hand;
            this.sequence = sequence;
        }

        /** Same crosshair result: block, face, point, "inside". */
        boolean sameHit(UseStamp o) {
            return o.x == x && o.y == y && o.z == z && o.face == face
                    && Float.compare(o.cursorX, cursorX) == 0 && Float.compare(o.cursorY, cursorY) == 0
                    && Float.compare(o.cursorZ, cursorZ) == 0
                    && (inside == null ? o.inside == null : inside.equals(o.inside));
        }

        public int getX() { return x; }
        public int getY() { return y; }
        public int getZ() { return z; }
        /** Clicked face 0..5 (DOWN, UP, NORTH, SOUTH, WEST, EAST). */
        public int getFace() { return face; }
        public float getCursorX() { return cursorX; }
        public float getCursorY() { return cursorY; }
        public float getCursorZ() { return cursorZ; }
        /** The packet's "inside the block" flag, null if the packet does not carry it. */
        public Boolean getInside() { return inside; }
        public int getHand() { return hand; }
        /** Sequence number (-1 if the packet does not carry it). */
        public int getSequence() { return sequence; }
        /** Sequence 0: vanilla starts from 1 (it increments the count before sending). */
        public boolean isSequenceZero() { return sequence == 0; }

        /** Number of the client tick (PlayerData.getClientTick()) in which it arrived. */
        public long getWindow() { return window; }
        /** Position among the tick's actions (0 = the first). */
        public int getIndex() { return index; }
        public long getArrivalMs() { return arrivalMs; }
        public int getRotationSeq() { return rotationSeq; }
        public int getFlyingSeq() { return flyingSeq; }
        /** The player's feet at the start of the tick (last position that arrived before the click). */
        public double getEyeBaseX() { return eyeBaseX; }
        public double getEyeBaseY() { return eyeBaseY; }
        public double getEyeBaseZ() { return eyeBaseZ; }
        /** Rotation known when the click arrived (the one of the previous tick). */
        public float getPreYaw() { return preYaw; }
        public float getPrePitch() { return prePitch; }
        /** Rotation at tick end (the one of the tick's movement: the click's crosshair target). Valid if closed. */
        public float getPostYaw() { return postYaw; }
        public float getPostPitch() { return postPitch; }

        /** Slot at the start of the tick, before any change (-1 = unknown). */
        public int getSlotBefore() { return slotBefore; }
        /** Slot at the moment of the click according to the packets (-1 = unknown). */
        public int getSlotAtClick() { return slotAtClick; }
        /** A slot change arrived before the click in the same tick. */
        public boolean isSwapBefore() { return swapBefore; }
        /** A real movement (excluding the replies to the server's teleport and rotation) before the click: "post". */
        public boolean isAfterMove() { return afterMove; }
        /** A teleport confirmation before the click in the same tick. */
        public boolean isTeleportBefore() { return teleportBefore; }
        /** Another use before the click in the same tick. */
        public boolean isAfterUse() { return afterUse; }
        /** A hit before the click in the same tick. */
        public boolean isAfterAttack() { return afterAttack; }
        /** Use, THEN slot change, THEN this click, in the same tick: impossible for vanilla. */
        public boolean isSandwich() { return sandwich; }
        /** Another click on a block in the same tick (with no hits in between) with a different point. */
        public boolean isDifferentHit() { return differentHit; }
        /** Off hand click without the main hand click on the same point right before it. */
        public boolean isOffWithoutMain() { return offWithoutMain; }
        /** Client 1.21.2 - 1.21.11 with tick end: the order can be judged. */
        public boolean isModern() { return modern; }

        /** A slot change after the click in the same tick. */
        public boolean isSlotAfter() { return slotAfter; }
        /** ...which puts back the slot from the start of the tick (silent swap and return). */
        public boolean isSwapBack() { return swapBack; }
        /** ...followed by another use or hit in the same tick. */
        public boolean isActionAfterSlot() { return actionAfterSlot; }
        /** A hit on an entity after the click in the same tick. */
        public boolean isAttackAfter() { return attackAfter; }
        /** One of our PONGs after the click, before the tick end. */
        public boolean isPongAfter() { return pongAfter; }
        /** A swing of the same hand after the click in the same tick. */
        public boolean isSwingAfter() { return swingAfter; }
        /**
         * A USE_ITEM of the same hand after the click in the same tick, before
         * another click of the same hand (a double click with the hoe:
         * the second click returns PASS and sends the use in the air, which is its own).
         */
        public boolean isUseItemAfter() { return useItemAfter; }
        /** A menu click, F or Q after the click in the same tick. */
        public boolean isInventoryAfter() { return inventoryAfter; }
        /** Real movements in the tick (excluding the replies to the server). Valid if closed. */
        public int getMovesInWindow() { return movesInWindow; }
        /** A teleport confirmation in the tick. Valid if closed. */
        public boolean isTeleportInWindow() { return teleportInWindow; }
        /** Tick end seen: all the "after" fields are final. */
        public boolean isClosed() { return closed; }
        /** Client 1.21.2 - 1.21.11 and tick closed. */
        public boolean isJudgeable() { return modern && closed; }

        // ---- geometry ----

        /**
         * Is the clicked point on the declared face of a full block?
         * The client's ray stops ON the face: the face's coordinate
         * is 0 or 1 (up to float rounding) and the other two lie
         * between 0 and 1. Only valid for full blocks (obsidian,
         * bedrock, anchor) and only if "inside" is false.
         */
        public boolean isCursorOnFace(double epsilon) {
            if (!Float.isFinite(cursorX) || !Float.isFinite(cursorY) || !Float.isFinite(cursorZ)) {
                return false;
            }
            double plane = (face == 1 || face == 3 || face == 5) ? 1.0 : 0.0;
            double onAxis;
            double a;
            double b;
            switch (face) {
                case 0: case 1: onAxis = cursorY; a = cursorX; b = cursorZ; break;
                case 2: case 3: onAxis = cursorZ; a = cursorX; b = cursorY; break;
                case 4: case 5: onAxis = cursorX; a = cursorY; b = cursorZ; break;
                default: return false;
            }
            return Math.abs(onAxis - plane) <= epsilon
                    && a >= -epsilon && a <= 1.0 + epsilon
                    && b >= -epsilon && b <= 1.0 + epsilon;
        }

        /**
         * The click lands EXACTLY at the center of the face (0.5, 0.5 in the two
         * face coordinates). A mouse ray gets there with
         * probability ~1e-14, EXCEPT when the eyes are exactly
         * on the center axis (feet at x.5/z.5 looking straight down or
         * up, for example just teleported to the center of a block):
         * then the ray really does pass through it. That case is excluded.
         *
         * @param eyeHeights possible heights of the eyes above the feet
         */
        public boolean isExactFaceCentre(double[] eyeHeights) {
            float a;
            float b;
            switch (face) {
                case 0: case 1: a = cursorX; b = cursorZ; break;
                case 2: case 3: a = cursorX; b = cursorY; break;
                case 4: case 5: a = cursorY; b = cursorZ; break;
                default: return false;
            }
            if (a != 0.5f || b != 0.5f) {
                return false;
            }
            return !eyesOnCentreAxis(eyeHeights);
        }

        /** Eyes at mid-block (exactly 0.5) on the two face coordinates. */
        private boolean eyesOnCentreAxis(double[] eyeHeights) {
            if (!Double.isFinite(eyeBaseX) || !Double.isFinite(eyeBaseY) || !Double.isFinite(eyeBaseZ)) {
                return true;
            }
            boolean hx = halfBlock(eyeBaseX);
            boolean hz = halfBlock(eyeBaseZ);
            boolean hy = false;
            for (double eye : eyeHeights) {
                hy |= halfBlock(eyeBaseY + eye);
            }
            switch (face) {
                case 0: case 1: return hx && hz;
                case 2: case 3: return hx && hy;
                case 4: case 5: return hy && hz;
                default: return false;
            }
        }

        private static boolean halfBlock(double v) {
            return Math.abs(v - Math.floor(v) - 0.5) < 1.0E-6;
        }
    }

    // =====================================================================
    //  Ray of the look against a full block (pure math)
    // =====================================================================

    /**
     * Distance along the ray at which the look enters the block's cube
     * (x..x+1), -1 if it does not enter within {@code reach}. Tries every eye
     * height and both rotations (before and after): one is enough.
     */
    public static double blockRay(UseStamp s, double[] eyeHeights, double reach) {
        double[] box = {s.x, s.y, s.z, s.x + 1.0, s.y + 1.0, s.z + 1.0};
        return boxRay(s.eyeBaseX, s.eyeBaseY, s.eyeBaseZ, eyeHeights,
                new float[][]{{s.postYaw, s.postPitch}, {s.preYaw, s.prePitch}}, box, reach);
    }

    /**
     * Does the ray (eyes = feet + height, for each rotation) enter {@code box}
     * within {@code reach}? Returns the shortest entry distance, -1 if never.
     */
    public static double boxRay(double feetX, double feetY, double feetZ, double[] eyeHeights,
                                float[][] rotations, double[] box, double reach) {
        if (!Double.isFinite(feetX) || !Double.isFinite(feetY) || !Double.isFinite(feetZ)) {
            return 0.0;
        }
        double best = -1.0;
        for (double eye : eyeHeights) {
            for (float[] rot : rotations) {
                double[] look = dev.prisma.ac.check.combat.HitboxMath.look(rot[0], rot[1]);
                double t = dev.prisma.ac.check.combat.HitRaycast.rayBoxEntry(feetX, feetY + eye, feetZ,
                        look[0], look[1], look[2], box);
                if (t >= 0.0 && t <= reach && (best < 0.0 || t < best)) {
                    best = t;
                }
            }
        }
        return best;
    }

    /**
     * How far (in blocks) the ray is from touching {@code box} within
     * {@code reach}: 0 if it touches it. For the messages.
     */
    public static double boxMiss(double feetX, double feetY, double feetZ, double[] eyeHeights,
                                 float[][] rotations, double[] box, double reach) {
        double best = Double.MAX_VALUE;
        for (double eye : eyeHeights) {
            for (float[] rot : rotations) {
                double[] look = dev.prisma.ac.check.combat.HitboxMath.look(rot[0], rot[1]);
                double m = dev.prisma.ac.check.combat.HitboxMath.miss(feetX, feetY + eye, feetZ,
                        look[0], look[1], look[2], box, 0.0, reach);
                best = Math.min(best, m);
            }
        }
        return best;
    }
}
