package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.TickTape;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CHECK - Auto Crystal (crystal aura, auto crystal "ghost").
 *
 * The crystal PvP cycle: right click on obsidian (the server creates the
 * crystal and sends it to the client), the client sees it, left click on the
 * crystal (it explodes). An auto crystal does both clicks by itself, at the right tick,
 * often without looking, sometimes in the same tick and sometimes hitting a
 * crystal the client has not received yet (guessing its id).
 *
 * The client does NOT predict the crystal: until the spawn arrives from the server
 * it does not even know its id. And within a tick vanilla handles all the
 * left clicks before the right ones, and sends actions only in the tick (never
 * while reading packets). Hence (see {@link TickTape}):
 *
 * <h3>A - hit on a crystal the client could not see yet</h3>
 * The hit arrives before the client has answered the PING sent BEFORE
 * the crystal spawn (so before it processed it), or it
 * hits an id never sent that shortly afterwards becomes a crystal ("ID
 * predict"). Applies to every client version. The hit is cancelled
 * when it is seen immediately.
 *
 * <h3>B - impossible hit order</h3>
 * Hit on the crystal after a use in the same tick ("piazza e rompi", place and break), hit
 * not immediately followed by the swing of the MAIN hand, slot change (1.21.4+),
 * menu clicks, F or Q after the hit in the same tick. The hit after a use
 * is cancelled.
 *
 * <h3>C - outside the tick</h3>
 * One of our PONGs arrives after the hit on the crystal before the tick end
 * (the hit was sent while the client was reading packets: a reaction to the
 * spawn from inside the network code), or a hit or placement after the movement
 * packet ("post" aura: cancelled).
 *
 * <h3>D - outside the crosshair</h3>
 * With the tick's aim (the rotation of the movement of the same tick) and from the
 * tick-start position, the ray does not enter the crystal's box
 * (2x2x2) within reach, nor the block it was placed on. Auras
 * that do not rotate. Scored with wide tolerances (three eye heights,
 * two rotations, the crystal's old position if it has just moved).
 *
 * <h3>E - impossible placement</h3>
 * The clicked point is not on the obsidian face, "inside block"
 * without actually being inside it, exactly the center of the face (Meteor, Wurst,
 * ThunderHack; except those who really have their eyes on the center axis),
 * sequence 0, off hand without the main hand right before, two
 * different points in the same tick, silent swap (use-slot change-use; since
 * 1.21.4 also just the slot change after the click), menu/F/Q after the click.
 * The placement is cancelled when it is seen immediately.
 *
 * <h3>F - machine reaction</h3>
 * On one's own crystals: the hit ALWAYS arrives in the very tick the
 * crystal appears, without missed clicks, even when the appearance shifts
 * (network, server tick). A person who double clicks hits at a
 * fixed delay from the placement: if the appearance shifts, their reaction
 * changes. Statistical: does not punish by default.
 *
 * Everything except A: only native 1.21.2 - 1.21.11 clients (tick end, order
 * verified). Bedrock players excluded. Client-side crystal optimizations
 * (Marlow's Crystal Optimizer and similar) remove the crystal as soon as it is
 * hit and redo the aim: none of the above changes.
 */
public final class AutoCrystalCheck extends Check {

    /** A crystal sent to this client. */
    private static final class Crystal {
        final int id;
        volatile double x;
        volatile double y;
        volatile double z;
        /** Where it was before the last move (pistons, plugins). */
        volatile double oldX;
        volatile double oldY;
        volatile double oldZ;
        volatile long movedAt;
        /** Number of the last PING sent before the spawn (0 = A is not judged). */
        final long seqAtSpawn;
        final long spawnedAt;
        /** Client tick in which the PONG of that PING came back (-1 = not yet). */
        volatile long seenWindow = -1L;
        /** Placed by this player, and in which client tick (-1 = no). */
        final long placeWindow;
        volatile boolean attacked;

        Crystal(int id, double x, double y, double z, long seqAtSpawn, long spawnedAt, long placeWindow) {
            this.id = id;
            this.x = x;
            this.y = y;
            this.z = z;
            this.oldX = x;
            this.oldY = y;
            this.oldZ = z;
            this.seqAtSpawn = seqAtSpawn;
            this.spawnedAt = spawnedAt;
            this.placeWindow = placeWindow;
        }

        static double[] box(double x, double y, double z) {
            return new double[]{x - 1.0, y, z - 1.0, x + 1.0, y + 2.0, z + 1.0};
        }
    }

    /** A hit to be judged at tick end (aim D). */
    private static final class Aim {
        final double[] box;
        final double[] oldBox;
        final double feetX;
        final double feetY;
        final double feetZ;
        final float preYaw;
        final float prePitch;

        Aim(double[] box, double[] oldBox, double feetX, double feetY, double feetZ, float preYaw, float prePitch) {
            this.box = box;
            this.oldBox = oldBox;
            this.feetX = feetX;
            this.feetY = feetY;
            this.feetZ = feetZ;
            this.preYaw = preYaw;
            this.prePitch = prePitch;
        }
    }

    /** A placement whose judging is completed when its tick closes. */
    private static final class Placement {
        final TickTape.UseStamp stamp;
        final long createdAt;
        boolean flaggedSwap;
        boolean flaggedPong;
        boolean flaggedItem;

        Placement(TickTape.UseStamp stamp, long createdAt) {
            this.stamp = stamp;
            this.createdAt = createdAt;
        }
    }

    // ---- written by the Netty thread, also read by the main thread ----
    private final Map<Integer, Crystal> crystals = new ConcurrentHashMap<>();
    /** Ids of recently destroyed crystals -> when. */
    private final Map<Integer, Long> gone = new ConcurrentHashMap<>();
    /** Crystals placed by this player, before the spawn is sent: id -> click tick. */
    private final Map<Integer, Long> ownPlaced = new ConcurrentHashMap<>();
    private volatile int maxSpawnedId;

    // ---- Netty only ----
    /** Hits on unknown ids: {id, ms}. */
    private final ArrayDeque<long[]> predicted = new ArrayDeque<>();
    private final List<Aim> aims = new ArrayList<>(2);
    private boolean crystalHitThisTick;
    private boolean pongFlaggedThisTick;
    private boolean slotFlaggedThisTick;
    private boolean sawSwing;
    private boolean sawDig;
    private boolean sawAttack;
    private boolean sawUse;
    private long lastStrayWindow = Long.MIN_VALUE;
    private int housekeeping;
    /** F: {reaction in ticks, delay from placement in ticks, clean 1/0}. */
    private final ArrayDeque<long[]> samples = new ArrayDeque<>();

    // ---- main thread only ----
    private final List<Placement> placements = new ArrayList<>(4);
    private TickTape.UseStamp lastPlaceStamp;
    private int lastPlaceX;
    private int lastPlaceY;
    private int lastPlaceZ;

    // ---- scores (Netty and main thread: synchronized) ----
    private double hardScore;
    private double aimScore;

    public AutoCrystalCheck(PlayerData data) {
        super(data, "Combat", "autocrystal");
    }

    // =====================================================================
    //  Crystals sent to the client (Netty thread, outgoing packets)
    // =====================================================================

    /** Every SPAWN_ENTITY actually sent (MONITOR, not cancelled). */
    public void onEntitySpawn(int id) {
        if (id > maxSpawnedId) {
            maxSpawnedId = id;
        }
    }

    /** SPAWN_ENTITY of an End crystal actually sent. */
    public void onCrystalSpawn(int id, double x, double y, double z) {
        long now = dev.prisma.ac.util.Clock.millis();
        Long place = ownPlaced.remove(id);
        // An id already sent (hidden and shown again by a plugin): the client
        // may still have the old copy, A is not judged.
        boolean known = crystals.containsKey(id) || gone.containsKey(id);
        Crystal crystal = new Crystal(id, x, y, z, known ? 0L : data.getTransactions().lastSentSeq(), now,
                place == null ? -1L : place);
        crystals.put(id, crystal);
        gone.remove(id);
        // A (ID predict): a hit on this id had already arrived before the spawn.
        for (Iterator<long[]> it = predicted.iterator(); it.hasNext(); ) {
            long[] p = it.next();
            if (p[0] == id) {
                it.remove();
                if (judgeAck()) {
                    hard(dev.prisma.ac.gui.Lang.t("A: colpo al cristallo ", "A: hit on crystal ") + id + dev.prisma.ac.gui.Lang.t(" arrivato ", " arrived ") + (now - p[1])
                            + dev.prisma.ac.gui.Lang.t(" ms PRIMA che il server lo spedisse (id indovinato)", " ms BEFORE the server sent it (guessed id)"));
                }
            }
        }
        if (crystals.size() > 512) {
            // should not happen (every crystal has its DESTROY): cleanup
            crystals.values().removeIf(c -> now - c.spawnedAt > 600_000L);
        }
    }

    /** A moved crystal (relative movement) sent to the client. */
    public void onEntityMove(int id, double dx, double dy, double dz) {
        Crystal c = crystals.get(id);
        if (c != null) {
            moveTo(c, c.x + dx, c.y + dy, c.z + dz);
        }
    }

    /** A teleported crystal (absolute position) sent to the client. */
    public void onEntityTeleport(int id, double x, double y, double z) {
        Crystal c = crystals.get(id);
        if (c != null) {
            moveTo(c, x, y, z);
        }
    }

    private static void moveTo(Crystal c, double x, double y, double z) {
        c.oldX = c.x;
        c.oldY = c.y;
        c.oldZ = c.z;
        c.x = x;
        c.y = y;
        c.z = z;
        c.movedAt = dev.prisma.ac.util.Clock.millis();
    }

    /** DESTROY_ENTITIES actually sent. */
    public void onEntityDestroy(int[] ids) {
        if (ids == null) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        for (int id : ids) {
            if (crystals.remove(id) != null) {
                gone.put(id, now);
            }
        }
        pruneGone(now);
    }

    /** Death or world change: the client discards all entities. */
    public void onRespawn() {
        long now = dev.prisma.ac.util.Clock.millis();
        for (Integer id : crystals.keySet()) {
            gone.put(id, now);
        }
        crystals.clear();
        predicted.clear();
        aims.clear();
        pruneGone(now);
    }

    private void pruneGone(long now) {
        if (gone.size() > 256) {
            gone.values().removeIf(at -> now - at > 5000L);
            if (gone.size() > 1024) {
                gone.clear();
            }
        }
    }

    /** true if the id is a crystal sent to this client (or recently destroyed). */
    public boolean isCrystal(int id) {
        return crystals.containsKey(id) || gone.containsKey(id);
    }

    // =====================================================================
    //  Client packets (Netty thread)
    // =====================================================================

    /**
     * Hit (INTERACT_ENTITY ATTACK), called BEFORE the tape records it.
     *
     * @return true if the hit must be cancelled
     */
    public boolean onAttackPacket(int id) {
        Crystal crystal = crystals.get(id);
        boolean tick = judgeTick();
        boolean cancel = false;
        long window = data.getClientTick();
        TickTape tape = data.getTickTape();
        if (crystal != null) {
            crystalHitThisTick = true;
            long acked = data.getTransactions().ackedSeq();
            if (judgeAck() && crystal.seqAtSpawn > 0L && acked < crystal.seqAtSpawn) {
                hard(dev.prisma.ac.gui.Lang.t("A: colpo al cristallo prima che il client potesse vederlo (conferma ", "A: crystal hit before the client could see it (confirmed ")
                        + acked + " < " + crystal.seqAtSpawn + ")");
                cancel = true;
            }
            if (tick) {
                if (tape.usedThisTick()) {
                    hard(dev.prisma.ac.gui.Lang.t("B: cristallo colpito dopo un uso nello stesso tick (piazza e rompi)", "B: crystal hit after a use in the same tick (place and break)"));
                    cancel = true;
                }
                if (tape.movedThisTick() && !data.recentlyTeleported() && !data.isInVehicle()) {
                    hard(dev.prisma.ac.gui.Lang.t("C: cristallo colpito dopo il pacchetto di movimento (aura post)", "C: crystal hit after the movement packet (post aura)"));
                    cancel = true;
                }
                if (!data.recentlyTeleported() && !data.isInVehicle() && aims.size() < 8) {
                    dev.prisma.ac.math.Vec2f rotation = data.getRotation();
                    boolean moved = dev.prisma.ac.util.Clock.millis() - crystal.movedAt < 1000L;
                    aims.add(new Aim(Crystal.box(crystal.x, crystal.y, crystal.z),
                            moved ? Crystal.box(crystal.oldX, crystal.oldY, crystal.oldZ) : null,
                            data.getLastX(), data.getLastY(), data.getLastZ(), rotation.getX(), rotation.getY()));
                }
                if (crystal.placeWindow >= 0L && !crystal.attacked && crystal.seenWindow >= 0L) {
                    boolean clean = lastStrayWindow <= crystal.placeWindow && !strayNow();
                    sample(window - crystal.seenWindow, window - crystal.placeWindow, clean);
                }
            }
            crystal.attacked = true;
        } else if (maxSpawnedId > 0 && id > maxSpawnedId && !gone.containsKey(id)) {
            // An id the client never received: if it soon becomes a
            // crystal, it was guessed (A, at the spawn).
            predicted.addLast(new long[]{id, dev.prisma.ac.util.Clock.millis()});
            while (predicted.size() > 16) {
                predicted.pollFirst();
            }
            if (tick && tape.usedThisTick()) {
                hard(dev.prisma.ac.gui.Lang.t("B: colpo a un'entita' mai spedita al client, dopo un uso nello stesso tick (id indovinato)", "B: hit on an entity never sent to the client, after a use in the same tick (guessed id)"));
                cancel = true;
            }
        } else if (tick && tape.usedThisTick()) {
            // Hit after a use on another entity: impossible anyway, it is
            // cancelled without accusing (it is not a crystal).
            cancel = true;
        }
        return cancel && setting("cancel", 1.0) >= 0.5;
    }

    /** The tape: the hit on {@code target} was followed (or not) by the swing of the main hand. */
    public void onAttackSwing(int target, boolean mainSwing) {
        if (!mainSwing && judgeTick() && isCrystal(target)) {
            hard(dev.prisma.ac.gui.Lang.t("B: colpo al cristallo senza lo swing della mano principale subito dopo", "B: crystal hit without the main-hand swing right after"));
        }
    }

    /** The tape: a menu click, F or Q after a hit in the same tick. */
    public void onItemMoveAfterAttack() {
        if (crystalHitThisTick && judgeTick()) {
            hard(dev.prisma.ac.gui.Lang.t("B: oggetti spostati (menu, F o Q) dopo il colpo al cristallo nello stesso tick", "B: items moved (menu, F or Q) after the crystal hit in the same tick"));
        }
    }

    /** One of our PONGs (with its sequence number). */
    public void onPong(long seq) {
        long window = data.getClientTick();
        for (Crystal crystal : crystals.values()) {
            if (crystal.seenWindow < 0L && crystal.seqAtSpawn > 0L && seq >= crystal.seqAtSpawn) {
                crystal.seenWindow = window;
            }
        }
        if (crystalHitThisTick && !pongFlaggedThisTick && judgeTick()) {
            pongFlaggedThisTick = true;
            hard(dev.prisma.ac.gui.Lang.t("C: colpo al cristallo fuori dal tick (un PONG e' arrivato dopo il colpo, prima della fine del tick)", "C: crystal hit outside the tick (a PONG arrived after the hit, before the end of the tick)"));
        }
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        switch (signal.getType()) {
            case SWING:
                sawSwing = true;
                break;
            case DIG_START:
                sawDig = true;
                break;
            case ATTACK:
                sawAttack = true;
                break;
            case USE:
                sawUse = true;
                break;
            case SLOT_CHANGE:
                // Since 1.21.4 the slot never changes after a hit in the same
                // tick (Argon "anti-weakness": sword, hit, previous slot).
                if (crystalHitThisTick && !slotFlaggedThisTick && judgeTick()
                        && data.getClientProtocol() >= TickTape.PROTOCOL_1_21_4) {
                    slotFlaggedThisTick = true;
                    hard(dev.prisma.ac.gui.Lang.t("B: cambio slot dopo il colpo al cristallo nello stesso tick", "B: slot change after the crystal hit in the same tick"));
                }
                break;
            case TICK_END:
                endTick();
                break;
            default:
                break;
        }
    }

    /** true if the current tick already has a left click that missed. */
    private boolean strayNow() {
        return sawDig || (sawSwing && !sawAttack && !sawUse);
    }

    private void endTick() {
        // At tick end the counter has already advanced: this tick is the previous one.
        long closed = data.getClientTick() - 1L;
        if (strayNow()) {
            lastStrayWindow = closed;
        }
        if (!aims.isEmpty()) {
            dev.prisma.ac.math.Vec2f post = data.getRotation();
            for (Aim aim : aims) {
                judgeAim(aim, post.getX(), post.getY());
            }
            aims.clear();
        }
        crystalHitThisTick = false;
        pongFlaggedThisTick = false;
        slotFlaggedThisTick = false;
        sawSwing = false;
        sawDig = false;
        sawAttack = false;
        sawUse = false;
        if (++housekeeping >= 20) {
            housekeeping = 0;
            long now = dev.prisma.ac.util.Clock.millis();
            while (!predicted.isEmpty() && now - predicted.peekFirst()[1] > 2000L) {
                predicted.pollFirst();
            }
            gone.values().removeIf(at -> now - at > 5000L);
            ownPlaced.values().removeIf(w -> closed - w > 200L);
        }
    }

    /** D: was the hit sent with the crystal in the crosshair and within reach? */
    private void judgeAim(Aim aim, float postYaw, float postPitch) {
        MovementContext c = data.getContext();
        double[] eyes = eyeHeights(c);
        double reach = c.attrEntityRange > 0.0 ? c.attrEntityRange : 3.0;
        float[][] rotations = {{postYaw, postPitch}, {aim.preYaw, aim.prePitch}};
        double slack = setting("reachSlack", 0.3);
        if (TickTape.boxRay(aim.feetX, aim.feetY, aim.feetZ, eyes, rotations, aim.box, reach + slack) >= 0.0
                || (aim.oldBox != null && TickTape.boxRay(aim.feetX, aim.feetY, aim.feetZ, eyes, rotations,
                aim.oldBox, reach + slack) >= 0.0)) {
            aimOk();
            return;
        }
        double far = TickTape.boxRay(aim.feetX, aim.feetY, aim.feetZ, eyes, rotations, aim.box, 8.0);
        if (far >= 0.0) {
            aimBad(dev.prisma.ac.gui.Lang.t("D: cristallo colpito a ", "D: crystal hit at ") + round(far) + dev.prisma.ac.gui.Lang.t(" blocchi (portata ", " blocks (reach ") + round(reach) + ")");
            return;
        }
        double miss = TickTape.boxMiss(aim.feetX, aim.feetY, aim.feetZ, eyes, rotations, aim.box, reach);
        if (aim.oldBox != null) {
            miss = Math.min(miss, TickTape.boxMiss(aim.feetX, aim.feetY, aim.feetZ, eyes, rotations,
                    aim.oldBox, reach));
        }
        if (miss > setting("aimMiss", 0.1)) {
            aimBad(dev.prisma.ac.gui.Lang.t("D: cristallo colpito fuori dal mirino (il raggio passa a ", "D: crystal hit off the crosshair (the ray misses it by ") + round(miss) + dev.prisma.ac.gui.Lang.t(" blocchi)", " blocks)"));
        } else {
            aimOk();
        }
    }

    /**
     * F: one sample for each own crystal hit. Machine-like if ALL of
     * the last {@code reactionSamples} are hit in the very tick of the
     * appearance, without missed clicks, and the delay from the placement has taken
     * at least two different values, each at least 3 times: the hand followed the
     * appearance, not a fixed rhythm.
     */
    private void sample(long reaction, long delay, boolean clean) {
        int size = Math.max(10, (int) setting("reactionSamples", 24.0));
        samples.addLast(new long[]{reaction, delay, clean ? 1L : 0L});
        while (samples.size() > size) {
            samples.pollFirst();
        }
        if (samples.size() < size) {
            return;
        }
        Map<Long, Integer> delays = new HashMap<>();
        for (long[] s : samples) {
            if (s[0] != 0L || s[2] == 0L) {
                return;
            }
            delays.merge(s[1], 1, Integer::sum);
        }
        int values = 0;
        for (int count : delays.values()) {
            if (count >= 3) {
                values++;
            }
        }
        if (values >= 2) {
            samples.clear();
            fail("F: " + size + dev.prisma.ac.gui.Lang.t(" cristalli propri colpiti tutti nel tick stesso in cui sono comparsi, senza", " own crystals all hit in the same tick they appeared, without")
                    + dev.prisma.ac.gui.Lang.t(" click a vuoto, anche quando la comparsa si spostava (ritardi dal piazzamento ", " missed clicks, even when the appearance timing shifted (delays from placement ") + delays.keySet()
                    + dev.prisma.ac.gui.Lang.t(" tick)", " ticks)"));
        }
    }

    // =====================================================================
    //  Placements (main thread)
    // =====================================================================

    /**
     * MAIN THREAD, from PlayerInteractEvent: right click with a crystal on
     * obsidian or bedrock.
     *
     * @param stamp the click stamp ({@link TickTape#pollUseStamp}), null if missing
     * @return true if the placement must be cancelled
     */
    public boolean onPlaceClick(TickTape.UseStamp stamp, int x, int y, int z) {
        lastPlaceStamp = stamp;
        lastPlaceX = x;
        lastPlaceY = y;
        lastPlaceZ = z;
        if (stamp == null || !stamp.isModern() || !judgeAck()) {
            return false;
        }
        boolean tick = judgeTick();
        boolean bad = false;
        String cursor = cursorProblem(stamp);
        if (cursor != null) {
            hard(dev.prisma.ac.gui.Lang.t("E: cristallo piazzato con ", "E: crystal placed with ") + cursor);
            bad = true;
        }
        if (stamp.isSequenceZero()) {
            hard(dev.prisma.ac.gui.Lang.t("E: piazzamento con numero di sequenza 0 (il client parte da 1)", "E: placement with sequence number 0 (the client starts from 1)"));
            bad = true;
        }
        Placement placement = new Placement(stamp, dev.prisma.ac.util.Clock.millis());
        if (tick) {
            if (stamp.isOffWithoutMain()) {
                hard(dev.prisma.ac.gui.Lang.t("E: cristallo piazzato con la mano sinistra senza il click della principale subito prima", "E: crystal placed with the off hand without the main-hand click right before"));
                bad = true;
            }
            if (stamp.isDifferentHit()) {
                hard(dev.prisma.ac.gui.Lang.t("E: due punti cliccati diversi nello stesso tick (il mirino e' uno per tick)", "E: two different clicked points in the same tick (there is one crosshair per tick)"));
                bad = true;
            }
            if (stamp.isSandwich()) {
                hard(dev.prisma.ac.gui.Lang.t("E: uso, cambio slot e piazzamento nello stesso tick (swap silenzioso)", "E: use, slot change and placement in the same tick (silent swap)"));
                bad = true;
            }
            if (stamp.isAfterMove() && !stamp.isTeleportBefore() && !data.recentlyTeleported()
                    && !data.isInVehicle()) {
                hard(dev.prisma.ac.gui.Lang.t("C: cristallo piazzato dopo il pacchetto di movimento (aura post)", "C: crystal placed after the movement packet (post aura)"));
                bad = true;
            }
            // What has already arrived after the click (usually the whole tick).
            if (swapAfter(stamp)) {
                placement.flaggedSwap = true;
                hard(dev.prisma.ac.gui.Lang.t("E: cambio slot dopo il piazzamento nello stesso tick (swap silenzioso", "E: slot change after the placement in the same tick (silent swap")
                        + (stamp.isSwapBack() ? dev.prisma.ac.gui.Lang.t(" e ritorno", " and back") : "") + ")");
                bad = true;
            }
            if (stamp.isInventoryAfter()) {
                placement.flaggedItem = true;
                hard(dev.prisma.ac.gui.Lang.t("E: oggetti spostati (menu, F o Q) dopo il piazzamento nello stesso tick", "E: items moved (menu, F or Q) after the placement in the same tick"));
                bad = true;
            }
            if (stamp.isPongAfter()) {
                placement.flaggedPong = true;
                hard(dev.prisma.ac.gui.Lang.t("C: cristallo piazzato fuori dal tick (un PONG e' arrivato dopo il click)", "C: crystal placed outside the tick (a PONG arrived after the click)"));
                bad = true;
            }
        }
        placements.add(placement);
        return bad && setting("cancel", 1.0) >= 0.5;
    }

    /**
     * MAIN THREAD, from EntityPlaceEvent (MONITOR, not cancelled): the crystal
     * exists; the spawn will be sent right after.
     */
    public void onCrystalPlaced(int entityId, int x, int y, int z) {
        TickTape.UseStamp stamp = lastPlaceStamp;
        long window = stamp != null && lastPlaceX == x && lastPlaceY == y && lastPlaceZ == z
                ? stamp.getWindow() : data.getClientTick();
        if (ownPlaced.size() > 64) {
            ownPlaced.clear();
        }
        ownPlaced.put(entityId, window);
    }

    /** MAIN THREAD, once per tick: the placements whose tick has closed. */
    public void tickMain() {
        if (placements.isEmpty()) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        for (Iterator<Placement> it = placements.iterator(); it.hasNext(); ) {
            Placement p = it.next();
            TickTape.UseStamp s = p.stamp;
            if (!s.isClosed()) {
                if (now - p.createdAt > 2000L) {
                    it.remove();
                }
                continue;
            }
            it.remove();
            if (!judgeTick()) {
                continue;
            }
            if (!p.flaggedSwap && swapAfter(s)) {
                hard(dev.prisma.ac.gui.Lang.t("E: cambio slot dopo il piazzamento nello stesso tick (swap silenzioso", "E: slot change after the placement in the same tick (silent swap")
                        + (s.isSwapBack() ? dev.prisma.ac.gui.Lang.t(" e ritorno", " and back") : "") + ")");
            }
            if (!p.flaggedItem && s.isInventoryAfter()) {
                hard(dev.prisma.ac.gui.Lang.t("E: oggetti spostati (menu, F o Q) dopo il piazzamento nello stesso tick", "E: items moved (menu, F or Q) after the placement in the same tick"));
            }
            if (!p.flaggedPong && s.isPongAfter()) {
                hard(dev.prisma.ac.gui.Lang.t("C: cristallo piazzato fuori dal tick (un PONG e' arrivato dopo il click)", "C: crystal placed outside the tick (a PONG arrived after the click)"));
            }
            if (!data.recentlyTeleported() && !data.isInVehicle() && !s.isTeleportInWindow()) {
                MovementContext c = data.getContext();
                double[] eyes = eyeHeights(c);
                double reach = (c.attrBlockRange > 0.0 ? c.attrBlockRange : 4.5) + 0.1;
                if (TickTape.blockRay(s, eyes, reach) < 0.0) {
                    double[] box = {s.getX(), s.getY(), s.getZ(), s.getX() + 1.0, s.getY() + 1.0, s.getZ() + 1.0};
                    double miss = TickTape.boxMiss(s.getEyeBaseX(), s.getEyeBaseY(), s.getEyeBaseZ(), eyes,
                            new float[][]{{s.getPostYaw(), s.getPostPitch()}, {s.getPreYaw(), s.getPrePitch()}},
                            box, reach);
                    if (miss > setting("aimMiss", 0.1)) {
                        aimBad(dev.prisma.ac.gui.Lang.t("D: cristallo piazzato senza guardare il blocco (il raggio passa a ", "D: crystal placed without looking at the block (the ray misses it by ")
                                + round(miss) + dev.prisma.ac.gui.Lang.t(" blocchi)", " blocks)"));
                    }
                } else {
                    aimOk();
                }
            }
            hardOk();
        }
    }

    /** Slot change after the click in the same tick, where vanilla cannot do it. */
    private boolean swapAfter(TickTape.UseStamp s) {
        if (!s.isSlotAfter()) {
            return false;
        }
        return s.isActionAfterSlot() || data.getClientProtocol() >= TickTape.PROTOCOL_1_21_4;
    }

    /**
     * Is the clicked point impossible for the client's ray? null if it is
     * fine, otherwise the description.
     */
    private String cursorProblem(TickTape.UseStamp s) {
        double[] eyes = eyeHeights(data.getContext());
        if (s.isExactFaceCentre(eyes)) {
            return dev.prisma.ac.gui.Lang.t("il punto esatto al centro della faccia (", "the exact point at the centre of the face (") + s.getCursorX() + ", " + s.getCursorY()
                    + ", " + s.getCursorZ() + ")";
        }
        if (Boolean.TRUE.equals(s.getInside())) {
            return eyeInside(s, data.getContext().attrScale) ? null
                    : dev.prisma.ac.gui.Lang.t("il flag \"dentro il blocco\" senza avere gli occhi nel blocco", "the \"inside block\" flag without the eyes being inside the block");
        }
        // The block has just changed (tall grass turned into obsidian): the
        // client may have clicked the old shape, outside the cube.
        if (data.blockChangedRecently(s.getX(), s.getY(), s.getZ(),
                Math.max(0, data.getTransactionPing()) + 300L)) {
            return null;
        }
        if (!s.isCursorOnFace(1.0E-4)) {
            return dev.prisma.ac.gui.Lang.t("un punto che non sta sulla faccia cliccata (", "a point that is not on the clicked face (") + s.getCursorX() + ", " + s.getCursorY()
                    + ", " + s.getCursorZ() + dev.prisma.ac.gui.Lang.t(", faccia ", ", face ") + s.getFace() + ")";
        }
        return null;
    }

    /** Can the eyes (at any possible height) be inside the clicked block? */
    static boolean eyeInside(TickTape.UseStamp s, double scale) {
        double fx = s.getEyeBaseX();
        double fy = s.getEyeBaseY();
        double fz = s.getEyeBaseZ();
        if (!Double.isFinite(fx) || !Double.isFinite(fy) || !Double.isFinite(fz)) {
            return true;
        }
        double k = Math.max(1.0, scale > 0.0 ? scale : 1.0);
        double m = 0.35;
        if (fx < s.getX() - m || fx > s.getX() + 1.0 + m || fz < s.getZ() - m || fz > s.getZ() + 1.0 + m) {
            return false;
        }
        // eyes from 0.4*scale to 1.62*scale above the feet, with margin
        return fy + 1.62 * k + m >= s.getY() && fy + 0.3 * Math.min(1.0, k) - m <= s.getY() + 1.0;
    }

    static double[] eyeHeights(MovementContext c) {
        double scale = c.attrScale > 0.0 ? c.attrScale : 1.0;
        return new double[]{1.62 * scale, 1.27 * scale, 0.4 * scale};
    }

    // =====================================================================
    //  Scores
    // =====================================================================

    /** Rules that do not depend on the tick boundary (A): every client, Bedrock excluded. */
    private boolean judgeAck() {
        return isEnabled() && !data.isBedrockClient();
    }

    /**
     * Rules on the packet order within the tick: native 1.21.2 - 1.21.11
     * clients. {@code tickOrder 0} turns them off (ViaVersion on the proxy: the server
     * believes old clients are native, and their tick ends are fake).
     */
    private boolean judgeTick() {
        int protocol = data.getClientProtocol();
        return judgeAck() && data.supportsTickEnd()
                && protocol >= PlayerData.PROTOCOL_1_21_2 && protocol <= TickTape.PROTOCOL_VERIFIED_MAX
                && setting("tickOrder", 1.0) >= 0.5;
    }

    /** A deterministic case: flags from the second one (maxBuffer 1). */
    private synchronized void hard(String info) {
        hardScore += 1.0;
        data.debug("&7autocrystal: " + info);
        if (hardScore > setting("maxBuffer", 1.0)) {
            hardScore = 0.0;
            fail(info);
        }
    }

    private synchronized void hardOk() {
        hardScore = Math.max(0.0, hardScore - setting("reward", 0.02));
    }

    private synchronized void aimBad(String info) {
        aimScore += 1.0;
        data.debug("&7autocrystal: " + info + " (" + round(aimScore) + ")");
        if (aimScore > setting("aimMaxBuffer", 3.0)) {
            aimScore = 0.0;
            fail(info);
        }
    }

    private synchronized void aimOk() {
        aimScore = Math.max(0.0, aimScore - setting("aimDecay", 0.05));
        hardScore = Math.max(0.0, hardScore - setting("reward", 0.02));
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
