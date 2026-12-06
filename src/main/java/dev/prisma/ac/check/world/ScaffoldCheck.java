package dev.prisma.ac.check.world;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlaceInfo;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK 12 - Scaffold (automatic bridging and impossible placements), v4.
 *
 * Techniques from AntiCheatAddition (angle, sprint, safewalk) and from Grim's
 * "scaffolding" family (RotationPlace, PositionPlace, FarPlace,
 * FabricatedPlace, MultiPlace, DuplicateRotPlace, InvalidPlace): all
 * rewritten from scratch, both projects are GPL-3.0.
 *
 * <h3>The signals, from the most certain to the most statistical</h3>
 * <ul>
 *   <li><b>C - faccia nascosta</b> (hidden face, weight 3): the clicked face is
 *       turned away from the eyes, for any possible eye height. A ray cannot
 *       hit a face from behind: it is geometry, not a threshold.</li>
 *   <li><b>E - fabricated cursor</b> (weight 3): the clicked point declared
 *       by the client is outside the block, or is not a number.</li>
 *   <li><b>D - too far</b> (weight 3): the block is beyond reach
 *       (BLOCK_INTERACTION_RANGE attribute) from all the possible eyes.</li>
 *   <li><b>A - angle</b> (weight 3): the view points away from the clicked
 *       face (more than 90 degrees).</li>
 *   <li><b>B - rotation</b> (weight 2): none of the player's rotations
 *       around the click (before, after, mixed) has a ray that hits the
 *       clicked block. This is the scaffold with "silent" rotations, or one that
 *       rotates only AFTER placing. v8: the rotations are chosen by the
 *       sequence number taken when the placement packet arrives (one
 *       before, the last one, and the next two), and judging happens only when
 *       the click's tick is closed. Before, "the last four" were used, which
 *       after lag could belong to a different moment.</li>
 *   <li><b>F - several blocks in one tick</b> (weight 2, client 1.21.2+): two
 *       different placements in the same client tick.</li>
 *   <li><b>H - safewalk</b> (weight 1): standing exactly on the edge without
 *       sneaking.</li>
 *   <li><b>I - rotazione ripetuta</b> (repeated rotation, weight 1): the yaw
 *       snap made to place (more than {@code repeatMinYaw} degrees) is identical
 *       to that of the previous placements, {@code repeatStreak} times in a row.
 *       v8: the comparison is made only if a NEW rotation has arrived since the
 *       last placement; before, while standing still, the same rotation was
 *       compared with itself.</li>
 * </ul>
 * v8: removed the "backwards sprint" (G). In 1.21 sprinting is decided by the
 * keys, and the movement right after a spin (ninja bridge) could
 * look backwards. Omni-sprint is now judged by the sprint check.
 *
 * <h3>0.12: modern scaffolds</h3>
 * The signals above are bypassed by sending "correct" rotations in the packets.
 * The new ones look at things a scaffold does not imitate (verified on the
 * bytecode of the 1.21.1 and 26.1.2 clients and on the Meteor, Wurst, Raven jars):
 * <ul>
 *   <li><b>M</b> (weight 3): the clicked point (the packet's exact floats)
 *       does not lie on the face plane of a full cube.</li>
 *   <li><b>N</b> (weight 2): exact center of the face in 3 placements out of 5.</li>
 *   <li><b>Q</b> (weight 3) and <b>R</b> (weight 2), client 1.21.2+: the EXACT
 *       rotation of the click's tick does not look at the block, or the point
 *       is not on its ray ({@link #strictAim}).</li>
 *   <li><b>J, K, L, O, P</b>, client 1.21.2+: the order of the packets in the
 *       tick, from the TickTape ({@link #judgeOrder}).</li>
 * </ul>
 * A is now judged with the click's rotations (on a closed tick), C only on
 * blocks made of a single box, H wants a movement in the last second, and
 * Bedrock is excluded from everything.
 */
public final class ScaffoldCheck extends Check {

    // ---- Netty: per client tick ----
    private boolean placedThisTick;
    private long lastPlacePos = Long.MIN_VALUE;
    private int lastPlaceFace = -1;
    private float lastCursorX = Float.NaN;
    private float lastCursorY = Float.NaN;
    private float lastCursorZ = Float.NaN;

    // ---- Netty -> main thread: the placements waiting for their event ----
    private final java.util.concurrent.ConcurrentLinkedQueue<Click> stamps =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    /** A right click on a block as it arrived (Netty thread, immutable). */
    private static final class Click {
        final int x;
        final int y;
        final int z;
        final int face;
        final float cx;
        final float cy;
        final float cz;
        final int inside;
        final int rotationSeq;
        final int flyingSeq;
        final long clientTick;
        final long at;

        Click(int x, int y, int z, int face, float cx, float cy, float cz, int inside,
              int rotationSeq, int flyingSeq, long clientTick, long at) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.face = face;
            this.cx = cx;
            this.cy = cy;
            this.cz = cz;
            this.inside = inside;
            this.rotationSeq = rotationSeq;
            this.flyingSeq = flyingSeq;
            this.clientTick = clientTick;
            this.at = at;
        }
    }

    // ---- main thread ----
    private float lastPlaceDeltaYaw = Float.NaN;
    private int lastPlaceRotationSeq = -1;
    private int repeatStreak;
    /** 0.12 (N): the last 5 placements, one bit for "cursor at the exact center". */
    private int centerBits;

    public ScaffoldCheck(PlayerData data) {
        super(data, "Scaffold", "scaffold");
    }

    // =====================================================================
    //  Netty thread: the placement packet
    // =====================================================================

    /** Every right click on a block (PLAYER_BLOCK_PLACEMENT). */
    public void onPlacementPacket(int faceId, float cx, float cy, float cz, int bx, int by, int bz) {
        onPlacementPacket(faceId, cx, cy, cz, bx, by, bz, -1);
    }

    /**
     * @param inside 0.12: the packet's "eyes inside the block" flag
     *               (1 yes, 0 no, -1 client that does not send it)
     */
    public void onPlacementPacket(int faceId, float cx, float cy, float cz, int bx, int by, int bz, int inside) {
        // 0.12: Bedrock (Geyser/Floodgate) excluded as in baritone and
        // switchaura: touch input does not aim with the view, and the clicked point
        // is made up by Geyser.
        if (!isEnabled() || data.isBedrockClient()) {
            return;
        }
        // E: non-numeric cursor or entirely outside (even for tall shapes).
        if (!Float.isFinite(cx) || !Float.isFinite(cy) || !Float.isFinite(cz)) {
            increaseBuffer(3.0, setting("maxBuffer", 10.0), dev.prisma.ac.gui.Lang.t("E: cursore non numerico", "E: non-numeric cursor"));
            return;
        }
        double eps = Math.ulp(1.0f) * 2.0;
        if (cx < -eps || cy < -eps || cz < -eps || cx > 1.5 + eps || cy > 1.5 + eps || cz > 1.5 + eps) {
            increaseBuffer(3.0, setting("maxBuffer", 10.0), dev.prisma.ac.gui.Lang.t("E: cursore fuori dal blocco (", "E: cursor outside the block (")
                    + MathUtil.round(cx, 3) + ", " + MathUtil.round(cy, 3) + ", " + MathUtil.round(cz, 3) + ")");
        }

        // v8: the moment of the click, for check B on the main thread.
        // 0.12: also the exact clicked point, for M, N and R.
        stamps.add(new Click(bx, by, bz, faceId, cx, cy, cz, inside, data.getRotationSeq(), data.getFlyingSeq(),
                data.getClientTick(), dev.prisma.ac.util.Clock.millis()));
        while (stamps.size() > 32) {
            stamps.poll();
        }

        // F: two DIFFERENT clicks in the same client tick.
        if (data.supportsTickEnd()) {
            long pos = key(bx, by, bz);
            boolean different = pos != lastPlacePos || faceId != lastPlaceFace
                    || cx != lastCursorX || cy != lastCursorY || cz != lastCursorZ;
            if (placedThisTick && different && !data.getContext().creative) {
                increaseBuffer(2.0, setting("maxBuffer", 10.0), dev.prisma.ac.gui.Lang.t("F: piu' piazzamenti nello stesso tick", "F: several placements in the same tick"));
            }
            placedThisTick = true;
            lastPlacePos = pos;
            lastPlaceFace = faceId;
            lastCursorX = cx;
            lastCursorY = cy;
            lastCursorZ = cz;
        }
    }

    public void onTickEnd() {
        placedThisTick = false;
    }

    /**
     * MAIN THREAD, on the placement event: the packet that caused it.
     * Packets arrive in order, so it is the oldest one in the queue with
     * the same clicked block; the ones before it (clicks on chests, doors,
     * cancelled clicks) did not get an event and are discarded. If there is
     * nothing matching, null is returned and B does not judge.
     */
    public void stamp(PlaceInfo info, int bx, int by, int bz) {
        stamp(info, bx, by, bz, null);
    }

    /**
     * 0.12: with the TickTape stamp, delivered on EVERY right click on a
     * block (PlayerInteractEvent) and not only on successful placements: it is
     * exactly the packet of this event. With only the per-position queue, a
     * click left without an event on the same block (cancelled click, double
     * click) could be taken instead of the real one, and B, Q, R, M, N judged
     * the wrong rotation and point.
     */
    public void stamp(PlaceInfo info, int bx, int by, int bz, dev.prisma.ac.data.TickTape.UseStamp tape) {
        if (tape != null && tape.getX() == bx && tape.getY() == by && tape.getZ() == bz) {
            // the queue is consumed anyway, to stay aligned
            stampFromQueue(new PlaceInfo(0.0, false, false, false, false, false), bx, by, bz);
            Boolean in = tape.getInside();
            info.withStamp(tape.getRotationSeq(), tape.getFlyingSeq(), tape.getWindow());
            info.withClick(tape.getFace(), tape.getCursorX(), tape.getCursorY(), tape.getCursorZ(),
                    in == null ? -1 : in ? 1 : 0);
            return;
        }
        stampFromQueue(info, bx, by, bz);
    }

    private void stampFromQueue(PlaceInfo info, int bx, int by, int bz) {
        long now = dev.prisma.ac.util.Clock.millis();
        boolean found = false;
        for (Click st : stamps) {
            if (st.x == bx && st.y == by && st.z == bz && now - st.at < 3000L) {
                found = true;
                break;
            }
        }
        if (!found) {
            return;
        }
        Click st;
        while ((st = stamps.poll()) != null) {
            if (st.x == bx && st.y == by && st.z == bz && now - st.at < 3000L) {
                info.withStamp(st.rotationSeq, st.flyingSeq, st.clientTick);
                info.withClick(st.face, st.cx, st.cy, st.cz, st.inside);
                return;
            }
        }
    }

    // =====================================================================
    //  main thread: the block has been placed
    // =====================================================================

    @Override
    public void onBlockPlace(PlaceInfo info) {
        if (!isEnabled()) {
            return;
        }
        if (data.recentlyTeleported() || data.isInVehicle() || data.getContext().creative
                || data.isBedrockClient()) {
            return;
        }

        double weight = 0.0;
        StringBuilder reason = new StringBuilder();

        // A. Impossible angle. 0.12: judged on a closed tick with the
        // click's rotations, like B (judgeRotation). The server rotation
        // here is the one of the tick BEFORE: a quick turn followed by the click in the
        // same tick (telly bridge) looked >90. Without the click's packet
        // (info.getAngle() only) it is no longer judged.

        if (info.hasGeometry() && info.getAgainstBox() != null && !info.isScaffolding()) {
            double[] box = info.getAgainstBox();
            double[] eyes = eyeRange(info);
            double t = setting("movementThreshold", 0.03);

            // C. Hidden face. 0.12: only for blocks made of a single box
            // (the outer box of stairs, cauldrons and hoppers contains visible
            // faces that looked "behind").
            if (!info.isIrregularShape() && hiddenFace(info, box, eyes, t)) {
                weight += 3.0;
                reason.append(dev.prisma.ac.gui.Lang.t("C: faccia nascosta ", "C: hidden face "));
            }

            // D. Too far (from the closest of the possible eye positions).
            double best = Double.MAX_VALUE;
            for (double eye : info.getEyeHeights()) {
                best = Math.min(best, distanceToBox(info.getFeetX(), info.getFeetY() + eye, info.getFeetZ(), box));
            }
            double maxReach = info.getRange() + Math.hypot(t, t) + setting("rangeSlack", 0.0);
            if (best > maxReach) {
                weight += 3.0;
                reason.append(dev.prisma.ac.gui.Lang.t("D: distanza=", "D: distance=")).append(MathUtil.round(best, 2)).append(' ');
            }

            // E. Cursor outside the block (with the real shape).
            double[] cursor = info.getCursor();
            if (cursor != null) {
                double max = info.isExtendedShape() ? 1.5 : 1.0;
                double up = Math.ulp(1.0f) * 2.0;
                double down = 1.0e-7;
                if (cursor[0] < -down || cursor[1] < -down || cursor[2] < -down
                        || cursor[0] > max + up || cursor[1] > max + up || cursor[2] > max + up) {
                    weight += 3.0;
                    reason.append(dev.prisma.ac.gui.Lang.t("E: cursore fuori ", "E: cursor outside "));
                }
            }

            // 0.12: M and N, on the exact clicked point of the packet.
            weight += judgeCursor(info, box, eyes, t, reason);
        }

        // H. Safewalk: standing on the edge without sneaking.
        if (info.isOnSneakBorder() && !info.isSneaking() && info.hasMovedRecently()) {
            weight += 1.0;
            reason.append("H: safewalk ");
        }

        // I. The same yaw snap repeated identically, placement after
        // placement. Only with a new rotation since the last placement.
        PlayerData.Rot[] recent = data.getRecentRotations();
        if (recent.length >= 2 && recent[0].seq != lastPlaceRotationSeq) {
            lastPlaceRotationSeq = recent[0].seq;
            float deltaYaw = recent[0].yaw - recent[1].yaw;
            if (Math.abs(deltaYaw) > setting("repeatMinYaw", 5.0) && !Float.isNaN(lastPlaceDeltaYaw)
                    && Math.abs(deltaYaw - lastPlaceDeltaYaw) < 1.0e-4f) {
                repeatStreak++;
                if (repeatStreak >= (int) setting("repeatStreak", 2.0)) {
                    weight += 1.0;
                    reason.append(dev.prisma.ac.gui.Lang.t("I: rotazione ripetuta x", "I: repeated rotation x")).append(repeatStreak + 1).append(' ');
                }
            } else {
                repeatStreak = 0;
            }
            lastPlaceDeltaYaw = deltaYaw;
        }

        if (weight > 0.0) {
            increaseBuffer(weight, setting("maxBuffer", 10.0), reason.toString().trim());
        } else {
            decreaseBuffer(setting("reward", 1.0));
        }
    }

    /**
     * B. One tick after the placement (main thread): now the recent rotations
     * also contain the one of the click's tick.
     */
    public void checkRotation(PlaceInfo info) {
        checkRotation(info, false);
    }

    /**
     * @param force judge even if the click's tick does not appear closed
     *              (after a few ticks of waiting: the rotations that have not
     *              arrived will not arrive)
     * @return false if the judgment is postponed, true otherwise
     */
    public boolean checkRotation(PlaceInfo info, boolean force) {
        // 0.12: only once per placement (the waiting loop also calls this
        // when it is the packet order that is not ready)
        if (info.isRotationJudged()) {
            return true;
        }
        boolean done = judgeRotation(info, force);
        if (done) {
            info.markRotationJudged();
        }
        return done;
    }

    /**
     * 0.12: J, K, L, O, P - the order of the packets in the click's tick, from
     * the TickTape (only native 1.21.2+ clients: the others do not have the
     * exact tick boundary). Judged on a closed tick.
     *
     * <h3>The vanilla order (bytecode 1.21.1 and 26.1.2)</h3>
     * Minecraft.tick: crosshair (pick), gameMode.tick (the slot), handleKeybinds
     * (keys 1-9, hits, right clicks: USE_ITEM_ON and right after it the SWING of
     * the same hand; USE_ITEM only if the click on the block "passes"), then the
     * player moves and ONE movement is sent, then the tick end.
     * <ul>
     *   <li><b>J</b> (weight 3): placed AFTER the tick's movement. Meteor
     *       with "rotate" sends the fake rotation in the movement and places in
     *       the callback that follows.</li>
     *   <li><b>K</b> (weight 3): USE_ITEM of the same hand after a
     *       successful placement. Vanilla stops after a Success; Wurst
     *       (rightClickBlock) always calls the use in the air as well.</li>
     *   <li><b>L</b> (weight 2, client 1.21.4+): slot changed for the click and
     *       put back right away, in the same tick (Meteor's "silent
     *       swap"). Vanilla sends the slot only before the actions.</li>
     *   <li><b>O</b> (weight 1.5): no swing of the same hand after the
     *       placement. Vanilla always sends it (LocalPlayer.swing);
     *       LiquidBounce "hide" and injected clients do not. Low weight: a
     *       placement the client believed had failed (desync) has no swing.</li>
     *   <li><b>P</b> (weight 2): more than one movement in the
     *       placement tick (excluding the teleport response). Wurst sends
     *       one extra fake rotation, LiquidBounce "on tick" two.</li>
     * </ul>
     *
     * @return false if the click's tick is not closed yet (retry)
     */
    public boolean judgeOrder(PlaceInfo info, boolean force) {
        if (info.isOrderJudged()) {
            return true;
        }
        dev.prisma.ac.data.TickTape.UseStamp s = info.getTape();
        if (s == null || info.isOrderExempt() || !isEnabled() || !s.isModern()) {
            // client without tick end: the stamp never closes, do not wait
            info.markOrderJudged();
            return true;
        }
        if (!s.isClosed() && !force) {
            return false;
        }
        info.markOrderJudged();
        if (!s.isJudgeable() || data.isInVehicle() || data.recentlyTeleported() || data.getContext().creative
                || data.isBedrockClient() || s.isTeleportBefore() || s.isTeleportInWindow()) {
            return true;
        }
        double weight = 0.0;
        StringBuilder reason = new StringBuilder();
        if (s.isAfterMove()) {
            weight += setting("postWeight", 3.0);
            reason.append(dev.prisma.ac.gui.Lang.t("J: piazzato dopo il movimento del tick ", "J: placed after the tick's movement "));
        }
        if (s.isUseItemAfter() && info.isBlockItem()) {
            weight += setting("useAfterWeight", 3.0);
            reason.append(dev.prisma.ac.gui.Lang.t("K: uso in aria dopo un piazzamento riuscito ", "K: use in the air after a successful placement "));
        }
        int protocol = data.getClientProtocol();
        if (s.isSwapBack() && protocol >= PROTOCOL_1_21_4) {
            weight += setting("swapBackWeight", 2.0);
            reason.append("L: slot ").append(s.getSlotAtClick()).append(dev.prisma.ac.gui.Lang.t(" solo per il click, poi di nuovo ", " only for the click, then back to "))
                    .append(s.getSlotBefore()).append(' ');
        }
        // 0.12.1 (26.3): the client no longer sends the swing for item use (it predicts it and the server shows it):
        // a 26.3 placement never has one
        if (!s.isSwingAfter() && info.isBlockItem() && data.getPhysicsProtocol() < PlayerData.PROTOCOL_26_3) {
            weight += setting("noSwingWeight", 1.5);
            reason.append(dev.prisma.ac.gui.Lang.t("O: piazzato senza swing ", "O: placed without swing "));
        }
        if (s.getMovesInWindow() > 1) {
            weight += setting("extraMoveWeight", 2.0);
            reason.append("P: ").append(s.getMovesInWindow()).append(dev.prisma.ac.gui.Lang.t(" movimenti nel tick del piazzamento ", " moves in the placement tick "));
        }
        if (weight > 0.0) {
            increaseBuffer(weight, setting("maxBuffer", 10.0), reason.toString().trim());
        }
        return true;
    }

    /** 0.12.1: extra rounds (one per tick, after the normal 4) to wait for the movement after the click: 1 s. */
    private static final int LATE_WAITS = 16;

    /** 1.21.4: pick block goes through the server, the slot no longer changes after a click. */
    private static final int PROTOCOL_1_21_4 = 769;

    private boolean judgeRotation(PlaceInfo info, boolean force) {
        if (!isEnabled() || !info.hasGeometry() || info.isScaffolding() || data.isInVehicle()
                || data.recentlyTeleported() || data.getContext().creative || data.isBedrockClient()) {
            return true;
        }
        double[] box = info.getAgainstBox();
        if (box == null) {
            return true;
        }
        // Full block, as Grim does: a small margin in the player's favor.
        double[] full = {Math.floor(box[0]), Math.floor(box[1]), Math.floor(box[2]),
                Math.floor(box[0]) + 1.0, Math.floor(box[1]) + 1.0, Math.floor(box[2]) + 1.0};
        double[] eyes = eyeRange(info);
        double t = setting("movementThreshold", 0.03);
        // Eyes inside the block: the ray already starts inside, it always hits.
        if (info.getFeetX() + t > full[0] && info.getFeetX() - t < full[3]
                && info.getFeetZ() + t > full[2] && info.getFeetZ() - t < full[5]
                && info.getFeetY() + eyes[1] + t > full[1] && info.getFeetY() + eyes[0] - t < full[4]) {
            return true;
        }
        if (!info.isStamped()) {
            // we do not know WHEN the click arrived: better not to judge
            return true;
        }
        int seq = info.getRotationSeq();
        // The click's tick must be closed: either a rotation has arrived
        // after the click, or a movement, or the tick end (1.21.2+). Otherwise
        // the correct rotation could still be on its way.
        // 0.12: with the real tick end (client 1.21.2+) we wait for exactly
        // that one: Q and R need the WHOLE click tick. And if after
        // 4 ticks it has not arrived (delayed network) we give up: judging A and
        // B without the click's rotation accused the telly bridge again.
        boolean exactClock = data.isModernClient() && data.supportsTickEnd();
        boolean closed = exactClock
                ? data.getClientTick() > info.getClientTick()
                : data.getRotationSeq() > seq || data.getFlyingSeq() > info.getFlyingSeq();
        if (exactClock && !closed) {
            if (!force) {
                return false;
            }
            // 0.12.1: before, we gave up here (return force): holding back the tick end of the click's tick for more than
            // 4 ticks was enough for A, B, Q, R to never judge. Vanilla sends it right after the tick's movement, so
            // under lag it arrives together with the others. If the movement AFTER the click (the rotation of the click's
            // tick) has already arrived, only the tick end is missing: A and B are judged (Q and R want the closed tick).
            // If that is missing too, we wait up to 1 s, then give up (packets held back that long are seen by timer and
            // blink).
            if (data.getRotationSeq() <= seq && data.getFlyingSeq() <= info.getFlyingSeq()) {
                return info.lateWait() >= LATE_WAITS;
            }
        }
        if (!closed && !force) {
            return false;
        }
        // Client without tick end: the movement number goes up BEFORE the
        // network thread records its rotation. We wait one extra tick
        // after seeing it closed, so that packet is finished.
        if (!exactClock && closed && !force && !info.isClosedSeen()) {
            info.markClosedSeen();
            return false;
        }
        // the rotations are read AFTER deciding that the tick is closed
        PlayerData.Rot[] all = data.getRecentRotations();
        // Candidates: one before the last one known at the click, the last one, and the two
        // after it (the one of the click's tick and one extra packet).
        java.util.List<PlayerData.Rot> list = new java.util.ArrayList<>(4);
        for (PlayerData.Rot r : all) {
            if (r.seq >= seq - 1 && r.seq <= seq + 2) {
                list.add(r);
            }
        }
        if (list.isEmpty()) {
            // too old (more than 16 rotations later): not judged
            return true;
        }
        // in arrival order: the oldest first
        list.sort((a, b) -> Integer.compare(a.seq, b.seq));
        int count = list.size();
        // A (0.12, here and not at the event): ALL the click's rotations
        // look away from the clicked face (beyond maxAngle). Absorbs B.
        double minAngle = Double.MAX_VALUE;
        for (PlayerData.Rot r : list) {
            minAngle = Math.min(minAngle, faceAngle(info, r.yaw, r.pitch));
        }
        if (minAngle > setting("maxAngle", 90.0)) {
            increaseBuffer(3.0, setting("maxBuffer", 10.0), dev.prisma.ac.gui.Lang.t("A: angolo=", "A: angle=") + MathUtil.round(minAngle, 1)
                    + dev.prisma.ac.gui.Lang.t(" con tutte le rotazioni del click", " with every rotation of the click"));
            return true;
        }
        double reach = info.getRange() + setting("rayExtra", 0.1);
        for (double eye : info.getEyeHeights()) {
            double ox = info.getFeetX();
            double oy = info.getFeetY() + eye;
            double oz = info.getFeetZ();
            for (int i = 0; i < count; i++) {
                for (int j = i; j < Math.min(count, i + 2); j++) {
                    // rotation i, and yaw i with pitch j (yaw and pitch can
                    // come from neighboring ticks)
                    PlayerData.Rot a = list.get(i);
                    PlayerData.Rot b = list.get(j);
                    if (rayHits(ox, oy, oz, a.yaw, b.pitch, reach, full)
                            || rayHits(ox, oy, oz, b.yaw, a.pitch, reach, full)) {
                        // B passes: for clients with the tick end we
                        // also look at the EXACT rotation (Q and R)
                        strictAim(info, all, full, reach);
                        return true;
                    }
                }
            }
        }
        increaseBuffer(2.0, setting("maxBuffer", 10.0), dev.prisma.ac.gui.Lang.t("B: piazzato senza guardare il blocco", "B: placed without looking at the block"));
        return true;
    }

    /**
     * 0.12: Q (rotation of the exact tick) and R (clicked point on the ray),
     * only for 1.21.2+ clients with the tick end.
     *
     * <h3>The vanilla rule (bytecode 1.21.1 and 26.1.2)</h3>
     * In the client tick the crosshair ray is computed AT THE START
     * (Minecraft.pick), then the clicks are handled (the placement starts from
     * there), then the player moves and the movement is sent, then the tick
     * end. No frame passes within a tick, so the rotation does not
     * change: the one that aimed the click is the one of the movement that
     * FOLLOWS it in the same tick, or (if the rotation has not changed and the
     * movement does not carry it) the last one that arrived before. A single
     * candidate, not four as in B, and the eye is the position of the last
     * movement. Whoever aims with the previous tick's rotation (LiquidBounce,
     * Raven), sends a fake rotation and then the real one (Wurst), or places
     * before rotating, does not pass.
     *
     * R: with a full cube the declared point must lie ON that ray.
     * In vanilla it is less than 6e-4 blocks away (sine table): a
     * scaffold that sends the face center or the point of another
     * rotation is not.
     */
    private void strictAim(PlaceInfo info, PlayerData.Rot[] all, double[] full, double reach) {
        if (!data.isModernClient() || !data.supportsTickEnd() || data.getClientTick() <= info.getClientTick()
                || setting("strict", 1.0) < 0.5) {
            // click's tick not closed by a real tick end: no certainty
            return;
        }
        PlayerData.Rot exact = exactRotation(all, info.getRotationSeq(), info.getClientTick());
        if (exact == null) {
            return;
        }
        double m = setting("strictMargin", 0.01);
        double[] grown = {full[0] - m, full[1] - m, full[2] - m, full[3] + m, full[4] + m, full[5] + m};
        boolean hit = false;
        double bestErr = Double.MAX_VALUE;
        boolean cursorKnown = info.hasRawClick() && info.isFullCube() && info.getInsideBlock() != 1;
        for (double eye : info.getEyeHeights()) {
            double ox = info.getFeetX();
            double oy = info.getFeetY() + eye;
            double oz = info.getFeetZ();
            if (!rayHits(ox, oy, oz, exact.yaw, exact.pitch, reach, grown)) {
                continue;
            }
            hit = true;
            if (cursorKnown) {
                bestErr = Math.min(bestErr, cursorError(info, full, ox, oy, oz, exact.yaw, exact.pitch));
            }
        }
        if (!hit) {
            increaseBuffer(setting("strictWeight", 3.0), setting("maxBuffer", 10.0),
                    dev.prisma.ac.gui.Lang.t("Q: la rotazione del tick del click non guarda il blocco", "Q: the rotation of the click tick does not look at the block"));
            return;
        }
        if (cursorKnown && bestErr != Double.MAX_VALUE && bestErr > setting("cursorTolerance", 0.01)) {
            increaseBuffer(setting("cursorWeight", 2.0), setting("maxBuffer", 10.0),
                    dev.prisma.ac.gui.Lang.t("R: punto cliccato fuori dal raggio (", "R: clicked point off the ray (") + MathUtil.round(bestErr, 3) + dev.prisma.ac.gui.Lang.t(" blocchi)", " blocks)"));
        }
    }

    /**
     * Angle (degrees) between the view (yaw, pitch) and the direction "toward the
     * clicked face" (the opposite of its normal), like the angle of A.
     */
    static double faceAngle(PlaceInfo info, float yaw, float pitch) {
        double yawRad = Math.toRadians(yaw);
        double pitchRad = Math.toRadians(pitch);
        double dx = -Math.sin(yawRad) * Math.cos(pitchRad);
        double dy = -Math.sin(pitchRad);
        double dz = Math.cos(yawRad) * Math.cos(pitchRad);
        double nx = -info.getFaceX();
        double ny = -info.getFaceY();
        double nz = -info.getFaceZ();
        double len = Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len < 1.0e-9) {
            return 0.0;
        }
        double cos = (dx * nx + dy * ny + dz * nz) / len;
        return Math.toDegrees(Math.acos(Math.max(-1.0, Math.min(1.0, cos))));
    }

    /**
     * The rotation that aimed the click: the first one that arrived AFTER the click
     * in the same client tick, otherwise the last one that arrived before. null if
     * it is no longer in the history.
     */
    static PlayerData.Rot exactRotation(PlayerData.Rot[] all, int clickSeq, long clickTick) {
        PlayerData.Rot after = null;
        PlayerData.Rot at = null;
        for (PlayerData.Rot r : all) {
            if (r.seq > clickSeq && r.tick == clickTick && (after == null || r.seq < after.seq)) {
                after = r;
            }
            if (r.seq == clickSeq) {
                at = r;
            }
        }
        return after != null ? after : at;
    }

    /**
     * Straight-line distance between the declared point and the ray (yaw,
     * pitch) from the eye. 0.12 (revision): before, it was measured ALONG the face
     * between the point and where the ray pierces it, and with the view almost
     * grazing the face (scale 0.8 while sneaking, above an enchanting table,
     * first click past the edge) the error of the client's sine table
     * (~1.4e-4 rad) was magnified up to 0.04 blocks: R accused honest players. The
     * distance from the ray stays below 6e-4 in all those cases.
     */
    static double cursorError(PlaceInfo info, double[] full, double ox, double oy, double oz, float yaw, float pitch) {
        double yawRad = Math.toRadians(yaw);
        double pitchRad = Math.toRadians(pitch);
        double dx = -Math.sin(yawRad) * Math.cos(pitchRad);
        double dy = -Math.sin(pitchRad);
        double dz = Math.cos(yawRad) * Math.cos(pitchRad);
        double vx = full[0] + info.getRawCursorX() - ox;
        double vy = full[1] + info.getRawCursorY() - oy;
        double vz = full[2] + info.getRawCursorZ() - oz;
        double along = vx * dx + vy * dy + vz * dz;
        if (along <= 0.0) {
            return Math.sqrt(vx * vx + vy * vy + vz * vz); // behind the eye
        }
        // |v x d| with d a unit vector
        double cx = vy * dz - vz * dy;
        double cy = vz * dx - vx * dz;
        double cz = vx * dy - vy * dx;
        return Math.sqrt(cx * cx + cy * cy + cz * cz);
    }

    /**
     * 0.12: M (face plane) and N (exact center) on the clicked point
     * as the client wrote it. Only for a full cube and with the eyes
     * outside the block: there vanilla takes the point with AABB.clip, which
     * puts it ON the face plane (error ~1e-14, and the float rounds it to
     * exactly 0 or 1). With the eyes inside the block the point is "eye +
     * 0.001 x direction", anywhere.
     *
     * @return the weight to add
     */
    private double judgeCursor(PlaceInfo info, double[] box, double[] eyes, double t, StringBuilder reason) {
        if (!info.hasRawClick() || !info.isFullCube() || info.getInsideBlock() == 1 || info.isScaffolding()) {
            return 0.0;
        }
        float cx = info.getRawCursorX();
        float cy = info.getRawCursorY();
        float cz = info.getRawCursorZ();
        double eps = Math.ulp(1.0f) * 2.0;
        if (cx < -eps || cy < -eps || cz < -eps || cx > 1.0 + eps || cy > 1.0 + eps || cz > 1.0 + eps) {
            return 0.0; // outside the block: that is already E
        }
        // Eyes (with the margin) inside the block: the packet's flag
        // is missing on old clients, so we also look at the geometry.
        if (info.getFeetX() + t > box[0] && info.getFeetX() - t < box[3]
                && info.getFeetZ() + t > box[2] && info.getFeetZ() - t < box[5]
                && info.getFeetY() + eyes[1] + t > box[1] && info.getFeetY() + eyes[0] - t < box[4]) {
            return 0.0;
        }
        int face = info.getRawFace();
        double weight = 0.0;
        double off = faceAxisError(face, cx, cy, cz);
        if (off > setting("planeTolerance", 1.0e-4)) {
            weight += 3.0;
            reason.append(dev.prisma.ac.gui.Lang.t("M: cursore fuori dalla faccia (", "M: cursor outside the face (")).append(MathUtil.round(cx, 3)).append(", ")
                    .append(MathUtil.round(cy, 3)).append(", ").append(MathUtil.round(cz, 3)).append(") ");
        }
        // N. Exact center of the face: precisely 0.5f on the two axes of the
        // face. The vanilla ray lands there only by coincidence, not three
        // times out of five. Clients 1.10 and earlier send the point in
        // sixteenths (0.5 = 8/16 is common): excluded. The only "repeatable"
        // vanilla case: eyes exactly at mid-block on BOTH axes
        // of the face and the view along the axis (pillar from a block center
        // looking straight down, after a teleport to spawn): the
        // sine table gives ~1e-16 of offset and the point is exactly
        // 0.5. Skipped.
        int protocol = data.getClientProtocol();
        boolean floatCursor = protocol < 0 || protocol >= PROTOCOL_1_11;
        boolean center = floatCursor && off <= setting("planeTolerance", 1.0e-4) && exactCenter(face, cx, cy, cz)
                && !eyesOnFaceCentre(info, face);
        centerBits = ((centerBits << 1) | (center ? 1 : 0)) & 0x1F;
        int streak = Integer.bitCount(centerBits);
        if (center && streak >= (int) setting("centerStreak", 3.0)) {
            weight += 2.0;
            reason.append(dev.prisma.ac.gui.Lang.t("N: cursore al centro esatto della faccia (", "N: cursor at the exact center of the face (")).append(streak).append("/5) ");
        }
        return weight;
    }

    /** 1.11: the first client that sends the clicked point as floats. */
    private static final int PROTOCOL_1_11 = 315;

    /** Eyes at mid-block (exactly 0.5) on both axes of the face. */
    static boolean eyesOnFaceCentre(PlaceInfo info, int face) {
        boolean x = halfBlock(info.getFeetX());
        boolean z = halfBlock(info.getFeetZ());
        boolean y = false;
        for (double eye : info.getEyeHeights()) {
            y |= halfBlock(info.getFeetY() + eye);
        }
        switch (face) {
            case 0:
            case 1:
                return x && z;
            case 2:
            case 3:
                return x && y;
            case 4:
            case 5:
                return y && z;
            default:
                return false;
        }
    }

    private static boolean halfBlock(double v) {
        return Math.abs(v - Math.floor(v) - 0.5) < 1.0e-6;
    }

    /** Distance of the "face" coordinate from its plane (0 or 1). */
    static double faceAxisError(int face, float cx, float cy, float cz) {
        switch (face) {
            case 0:
                return Math.abs(cy);
            case 1:
                return Math.abs(cy - 1.0);
            case 2:
                return Math.abs(cz);
            case 3:
                return Math.abs(cz - 1.0);
            case 4:
                return Math.abs(cx);
            case 5:
                return Math.abs(cx - 1.0);
            default:
                return 0.0;
        }
    }

    /** The two coordinates on the face are exactly 0.5f. */
    static boolean exactCenter(int face, float cx, float cy, float cz) {
        switch (face) {
            case 0:
            case 1:
                return cx == 0.5f && cz == 0.5f;
            case 2:
            case 3:
                return cx == 0.5f && cy == 0.5f;
            case 4:
            case 5:
                return cy == 0.5f && cz == 0.5f;
            default:
                return false;
        }
    }

    // =====================================================================
    //  geometry
    // =====================================================================

    /** Minimum and maximum eye height among the possible ones. */
    private static double[] eyeRange(PlaceInfo info) {
        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        for (double e : info.getEyeHeights()) {
            min = Math.min(min, e);
            max = Math.max(max, e);
        }
        return new double[]{min, max};
    }

    /** Grim PositionPlace, rewritten: is the clicked face behind all the possible eyes? */
    static boolean hiddenFace(PlaceInfo info, double[] box, double[] eyes, double t) {
        double minX = info.getFeetX() - t;
        double maxX = info.getFeetX() + t;
        double minY = info.getFeetY() + eyes[0] - t;
        double maxY = info.getFeetY() + eyes[1] + t;
        double minZ = info.getFeetZ() - t;
        double maxZ = info.getFeetZ() + t;
        // Eyes inside the block's bounding box: they can see every face.
        if (maxX > box[0] && minX < box[3] && maxY > box[1] && minY < box[4] && maxZ > box[2] && minZ < box[5]) {
            return false;
        }
        int fx = info.getFaceX();
        int fy = info.getFaceY();
        int fz = info.getFaceZ();
        if (fz < 0) {
            return minZ > box[2];
        }
        if (fz > 0) {
            return maxZ < box[5];
        }
        if (fx > 0) {
            return maxX < box[3];
        }
        if (fx < 0) {
            return minX > box[0];
        }
        if (fy > 0) {
            return maxY < box[4];
        }
        if (fy < 0) {
            return minY > box[1];
        }
        return false;
    }

    static double distanceToBox(double x, double y, double z, double[] box) {
        double dx = Math.max(Math.max(box[0] - x, 0.0), x - box[3]);
        double dy = Math.max(Math.max(box[1] - y, 0.0), y - box[4]);
        double dz = Math.max(Math.max(box[2] - z, 0.0), z - box[5]);
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /** Does the view ray (yaw, pitch) from the eye hit the bounding box within {@code reach}? */
    static boolean rayHits(double ox, double oy, double oz, float yaw, float pitch, double reach, double[] box) {
        double yawRad = Math.toRadians(yaw);
        double pitchRad = Math.toRadians(pitch);
        double dx = -Math.sin(yawRad) * Math.cos(pitchRad);
        double dy = -Math.sin(pitchRad);
        double dz = Math.cos(yawRad) * Math.cos(pitchRad);
        double tMin = 0.0;
        double tMax = reach;
        double[] o = {ox, oy, oz};
        double[] d = {dx, dy, dz};
        for (int axis = 0; axis < 3; axis++) {
            double min = box[axis];
            double max = box[axis + 3];
            if (Math.abs(d[axis]) < 1.0e-12) {
                if (o[axis] < min || o[axis] > max) {
                    return false;
                }
                continue;
            }
            double t1 = (min - o[axis]) / d[axis];
            double t2 = (max - o[axis]) / d[axis];
            if (t1 > t2) {
                double tmp = t1;
                t1 = t2;
                t2 = tmp;
            }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMin > tMax) {
                return false;
            }
        }
        return true;
    }

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (long) (y & 0xFFF);
    }
}
