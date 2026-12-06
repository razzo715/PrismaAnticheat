package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.TickTape;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * CHECK - Auto Anchor (anchor aura, anchor macro).
 *
 * The anchor cycle outside the Nether: you place the anchor, switch to
 * glowstone and charge it (right click), switch to another item and make it
 * explode (right click). A macro does the slot changes and the clicks on its own,
 * on the tick; an aura does them even without looking at the anchor.
 *
 * Within a tick the vanilla client sends the slot only before the first
 * action, computes the crosshair target only once and sends actions only in the tick,
 * before the movement (see {@link TickTape}). So "glowstone, charge,
 * other slot, explode" in the same tick is impossible: it takes two ticks.
 * Here the charge and explosion clicks are judged; the placement
 * of the anchor is a block like any other (scaffold, airplace).
 *
 * <h3>A - silent swap</h3>
 * A use, then a slot change, then this click, in the same tick (charge and
 * explosion together): impossible on every 1.21.2+. Since 1.21.4 also just the
 * slot change after the click in the same tick (the slot put back), and on
 * all versions a menu click, F or Q after the click. The click is cancelled
 * when it is seen right away (the explosion does not happen).
 *
 * <h3>B - impossible click</h3>
 * On the anchor (full block) the client's ray stops at the face:
 * point outside the face, "inside the block" without having the eyes there (Meteor
 * clicks the center of the anchor), exactly the center of the face (except
 * someone who really has the eyes on the center axis). And also: sequence 0, off
 * hand without the main hand right before, two different points in the same
 * tick. The click is cancelled.
 *
 * <h3>C - outside the tick</h3>
 * Click after the movement packet ("post" aura) or followed by one of our
 * PONGs before the tick end (sent while the client was reading the
 * packets).
 *
 * <h3>D - anchor outside the crosshair</h3>
 * With the tick's crosshair the ray does not enter the anchor within block
 * reach. Scoring with wide tolerances.
 *
 * <h3>E - macro rhythm</h3>
 * Charge and explosion with the slot change in the SAME tick as the click, one
 * tick apart (the minimum possible), for macroCycles anchors in a row. A
 * person presses the key and then clicks: usually in different ticks, and not at
 * the minimum for many anchors. A slower fixed rhythm does not count: on the bench
 * even a fast person holds it. Statistical: does not punish by default.
 *
 * Only native 1.21.2 - 1.21.11 clients; Bedrock excluded.
 */
public final class AutoAnchorCheck extends Check {

    public static final int OTHER = 0;
    public static final int CHARGE = 2;
    public static final int EXPLODE = 3;

    /** A click on the anchor whose judging is finished when its tick closes. */
    private static final class Click {
        final TickTape.UseStamp stamp;
        final int kind;
        final long anchorKey;
        final long createdAt;
        boolean flaggedSwap;
        boolean flaggedPong;
        boolean flaggedItem;

        Click(TickTape.UseStamp stamp, int kind, long anchorKey, long createdAt) {
            this.stamp = stamp;
            this.kind = kind;
            this.anchorKey = anchorKey;
            this.createdAt = createdAt;
        }
    }

    /** The cycle of an anchor: last charge. */
    private static final class Cycle {
        long lastChargeWindow = Long.MIN_VALUE;
        boolean lastChargeSwap;
        long touchedAt;
    }

    // ---- main thread only ----
    private final List<Click> clicks = new ArrayList<>(4);
    /** Anchors that the client surely knows as anchors: position -> since when. */
    private final Map<Long, Long> known = new HashMap<>();
    private final Map<Long, Cycle> cycles = new HashMap<>();
    private int macroStreak;

    private double hardScore;
    private double aimScore;

    public AutoAnchorCheck(PlayerData data) {
        super(data, "Combat", "autoanchor");
    }

    /**
     * MAIN THREAD, from PlayerInteractEvent (right click on the anchor).
     *
     * @param stamp the click's stamp ({@link TickTape#pollUseStamp}), null if missing
     * @param kind  CHARGE or EXPLODE (OTHER = not judged)
     * @return true if the click must be cancelled
     */
    public boolean onAnchorClick(TickTape.UseStamp stamp, int kind, int ax, int ay, int az) {
        if ((kind != CHARGE && kind != EXPLODE) || stamp == null || !stamp.isModern() || !judgeAck()) {
            return false;
        }
        boolean tick = judgeTick();
        boolean bad = false;
        String cursor = cursorProblem(stamp);
        if (cursor != null) {
            hard("B: " + name(kind) + dev.prisma.ac.gui.Lang.t(" con ", " with ") + cursor);
            bad = true;
        }
        if (stamp.isSequenceZero()) {
            hard("B: " + name(kind) + dev.prisma.ac.gui.Lang.t(" con numero di sequenza 0 (il client parte da 1)", " with sequence number 0 (the client starts from 1)"));
            bad = true;
        }
        Click click = new Click(stamp, kind, key(ax, ay, az), dev.prisma.ac.util.Clock.millis());
        known.putIfAbsent(click.anchorKey, click.createdAt);
        if (tick) {
            if (stamp.isOffWithoutMain()) {
                hard("B: " + name(kind) + dev.prisma.ac.gui.Lang.t(" con la mano sinistra senza il click della principale subito prima", " with the offhand without a main hand click right before"));
                bad = true;
            }
            if (stamp.isDifferentHit()) {
                hard(dev.prisma.ac.gui.Lang.t("B: due punti cliccati diversi nello stesso tick (il mirino e' uno per tick)", "B: two different clicked points in the same tick (there is one crosshair per tick)"));
                bad = true;
            }
            if (stamp.isSandwich()) {
                hard(dev.prisma.ac.gui.Lang.t("A: uso, cambio slot e ", "A: use, slot change and ") + name(kind) + dev.prisma.ac.gui.Lang.t(" nello stesso tick (swap silenzioso)", " in the same tick (silent swap)"));
                bad = true;
            }
            if (stamp.isAfterMove() && !stamp.isTeleportBefore() && !data.recentlyTeleported()
                    && !data.isInVehicle()) {
                hard("C: " + name(kind) + dev.prisma.ac.gui.Lang.t(" dopo il pacchetto di movimento (aura post)", " after the movement packet (aura post)"));
                bad = true;
            }
            if (swapAfter(stamp)) {
                click.flaggedSwap = true;
                hard(dev.prisma.ac.gui.Lang.t("A: cambio slot dopo ", "A: slot change after ") + name(kind) + dev.prisma.ac.gui.Lang.t(" nello stesso tick (swap silenzioso", " in the same tick (silent swap")
                        + (stamp.isSwapBack() ? dev.prisma.ac.gui.Lang.t(" e ritorno", " and back") : "") + ")");
                bad = true;
            }
            if (stamp.isInventoryAfter()) {
                click.flaggedItem = true;
                hard(dev.prisma.ac.gui.Lang.t("A: oggetti spostati (menu, F o Q) dopo ", "A: items moved (menu, F or Q) after ") + name(kind) + dev.prisma.ac.gui.Lang.t(" nello stesso tick", " in the same tick"));
                bad = true;
            }
            if (stamp.isPongAfter()) {
                click.flaggedPong = true;
                hard("C: " + name(kind) + dev.prisma.ac.gui.Lang.t(" fuori dal tick (un PONG e' arrivato dopo il click)", " outside the tick (a PONG arrived after the click)"));
                bad = true;
            }
        }
        clicks.add(click);
        return bad && setting("cancel", 1.0) >= 0.5;
    }

    /**
     * MAIN THREAD, from BlockPlaceEvent: the player placed an anchor. Their
     * client predicted it: it sees it as an anchor right away.
     */
    public void onOwnAnchorPlaced(int x, int y, int z) {
        if (known.size() > 256) {
            known.clear();
        }
        known.put(key(x, y, z), dev.prisma.ac.util.Clock.millis() - 60_000L);
    }

    /** An anchor known to the client for long enough (placed by them or already clicked before). */
    private boolean knownAnchor(int x, int y, int z) {
        Long since = known.get(key(x, y, z));
        return since != null && dev.prisma.ac.util.Clock.millis() - since
                > Math.max(0, data.getTransactionPing()) + 300L;
    }

    /** MAIN THREAD, once per tick. */
    public void tickMain() {
        long now = dev.prisma.ac.util.Clock.millis();
        if (!clicks.isEmpty()) {
            for (Iterator<Click> it = clicks.iterator(); it.hasNext(); ) {
                Click c = it.next();
                if (!c.stamp.isClosed()) {
                    if (now - c.createdAt > 2000L) {
                        it.remove();
                    }
                    continue;
                }
                it.remove();
                if (judgeTick()) {
                    judgeClosed(c);
                }
            }
        }
        if (!cycles.isEmpty()) {
            cycles.values().removeIf(cy -> now - cy.touchedAt > 10_000L);
        }
        if (!known.isEmpty() && (now & 0x3FF) < 50) {
            known.values().removeIf(at -> now - at > 120_000L);
        }
    }

    private void judgeClosed(Click c) {
        TickTape.UseStamp s = c.stamp;
        if (!c.flaggedSwap && swapAfter(s)) {
            hard(dev.prisma.ac.gui.Lang.t("A: cambio slot dopo ", "A: slot change after ") + name(c.kind) + dev.prisma.ac.gui.Lang.t(" nello stesso tick (swap silenzioso", " in the same tick (silent swap")
                    + (s.isSwapBack() ? dev.prisma.ac.gui.Lang.t(" e ritorno", " and back") : "") + ")");
        }
        if (!c.flaggedItem && s.isInventoryAfter()) {
            hard(dev.prisma.ac.gui.Lang.t("A: oggetti spostati (menu, F o Q) dopo ", "A: items moved (menu, F or Q) after ") + name(c.kind) + dev.prisma.ac.gui.Lang.t(" nello stesso tick", " in the same tick"));
        }
        if (!c.flaggedPong && s.isPongAfter()) {
            hard("C: " + name(c.kind) + dev.prisma.ac.gui.Lang.t(" fuori dal tick (un PONG e' arrivato dopo il click)", " outside the tick (a PONG arrived after the click)"));
        }
        // D: the anchor in the crosshair.
        if (!data.recentlyTeleported() && !data.isInVehicle() && !s.isTeleportInWindow()) {
            MovementContext ctx = data.getContext();
            double[] eyes = AutoCrystalCheck.eyeHeights(ctx);
            double reach = (ctx.attrBlockRange > 0.0 ? ctx.attrBlockRange : 4.5) + 0.1;
            if (TickTape.blockRay(s, eyes, reach) < 0.0) {
                double[] box = {s.getX(), s.getY(), s.getZ(), s.getX() + 1.0, s.getY() + 1.0, s.getZ() + 1.0};
                double miss = TickTape.boxMiss(s.getEyeBaseX(), s.getEyeBaseY(), s.getEyeBaseZ(), eyes,
                        new float[][]{{s.getPostYaw(), s.getPostPitch()}, {s.getPreYaw(), s.getPrePitch()}},
                        box, reach);
                if (miss > setting("aimMiss", 0.1)) {
                    aimBad("D: " + name(c.kind) + dev.prisma.ac.gui.Lang.t(" senza guardare l'ancora (il raggio passa a ", " without looking at the anchor (the ray misses it by ")
                            + round(miss) + dev.prisma.ac.gui.Lang.t(" blocchi)", " blocks)"));
                } else {
                    aimOk();
                }
            } else {
                aimOk();
            }
        }
        hardOk();
        // E: the charge -> explosion rhythm.
        if (c.kind == CHARGE) {
            Cycle cycle = cycles.computeIfAbsent(c.anchorKey, k -> new Cycle());
            cycle.lastChargeWindow = s.getWindow();
            cycle.lastChargeSwap = s.isSwapBefore();
            cycle.touchedAt = dev.prisma.ac.util.Clock.millis();
        } else if (c.kind == EXPLODE) {
            Cycle cycle = cycles.remove(c.anchorKey);
            if (cycle != null && cycle.lastChargeWindow != Long.MIN_VALUE) {
                long gap = s.getWindow() - cycle.lastChargeWindow;
                boolean swaps = cycle.lastChargeSwap && s.isSwapBefore();
                // Only the minimum possible (1 tick): a slower fixed rhythm
                // is held even by a fast person (bench: humans at 3 ticks).
                boolean robotic = swaps && gap >= 0L && gap <= 1L;
                if (robotic) {
                    macroStreak++;
                    data.debug(dev.prisma.ac.gui.Lang.t("&7autoanchor: ciclo da macro ", "&7autoanchor: macro cycle ") + macroStreak + dev.prisma.ac.gui.Lang.t(" (carica -> esplosione ", " (charge -> explosion ")
                            + gap + dev.prisma.ac.gui.Lang.t(" tick, slot cambiato nel tick del click)", " tick, slot changed in the click's tick)"));
                    int needed = (int) setting("macroCycles", 8.0);
                    if (macroStreak >= Math.max(2, needed)) {
                        macroStreak = 0;
                        fail("E: " + needed + dev.prisma.ac.gui.Lang.t(" ancore di fila caricate e fatte esplodere col cambio slot nello", " anchors in a row charged and exploded with the slot change in the")
                                + dev.prisma.ac.gui.Lang.t(" stesso tick del click, a ", " same tick as the click, at ") + gap + dev.prisma.ac.gui.Lang.t(" tick (il minimo: ritmo da macro)", " tick (the minimum: macro rhythm)"));
                    }
                } else {
                    macroStreak = 0;
                }
            }
        }
    }

    /** Slot change after the click in the same tick, where vanilla cannot. */
    private boolean swapAfter(TickTape.UseStamp s) {
        if (!s.isSlotAfter()) {
            return false;
        }
        return s.isActionAfterSlot() || data.getClientProtocol() >= TickTape.PROTOCOL_1_21_4;
    }

    /** Is the clicked point on the anchor impossible? null if it is fine. */
    private String cursorProblem(TickTape.UseStamp s) {
        if (s.isExactFaceCentre(AutoCrystalCheck.eyeHeights(data.getContext()))) {
            return dev.prisma.ac.gui.Lang.t("il punto esatto al centro della faccia (", "the exact point at the centre of the face (") + s.getCursorX() + ", " + s.getCursorY()
                    + ", " + s.getCursorZ() + ")";
        }
        if (Boolean.TRUE.equals(s.getInside())) {
            return AutoCrystalCheck.eyeInside(s, data.getContext().attrScale) ? null
                    : dev.prisma.ac.gui.Lang.t("il flag \"dentro il blocco\" senza avere gli occhi nell'ancora", "the \"inside block\" flag without the eyes being in the anchor");
        }
        // The anchor has just appeared (placed by someone else) in place of a
        // block with another shape: the client may have clicked that one. The
        // charges change the state but not the shape: an already known anchor no.
        if (!knownAnchor(s.getX(), s.getY(), s.getZ()) && data.blockChangedRecently(s.getX(), s.getY(), s.getZ(),
                Math.max(0, data.getTransactionPing()) + 300L)) {
            return null;
        }
        if (!s.isCursorOnFace(1.0E-4)) {
            return dev.prisma.ac.gui.Lang.t("un punto che non sta sulla faccia cliccata (", "a point that is not on the clicked face (") + s.getCursorX() + ", " + s.getCursorY()
                    + ", " + s.getCursorZ() + dev.prisma.ac.gui.Lang.t(", faccia ", ", face ") + s.getFace() + ")";
        }
        return null;
    }

    /** Rules with no order in the tick (B on the clicked point): Bedrock excluded. */
    private boolean judgeAck() {
        return isEnabled() && !data.isBedrockClient();
    }

    /** Rules on the order in the tick: native 1.21.2 - 1.21.11, {@code tickOrder 1}. */
    private boolean judgeTick() {
        int protocol = data.getClientProtocol();
        return judgeAck() && data.supportsTickEnd()
                && protocol >= PlayerData.PROTOCOL_1_21_2 && protocol <= TickTape.PROTOCOL_VERIFIED_MAX
                && setting("tickOrder", 1.0) >= 0.5;
    }

    private static String name(int kind) {
        switch (kind) {
            case CHARGE: return dev.prisma.ac.gui.Lang.t("carica", "charge");
            case EXPLODE: return dev.prisma.ac.gui.Lang.t("esplosione", "explosion");
            default: return "click";
        }
    }

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }

    private void hard(String info) {
        hardScore += 1.0;
        data.debug("&7autoanchor: " + info);
        if (hardScore > setting("maxBuffer", 1.0)) {
            hardScore = 0.0;
            fail(info);
        }
    }

    private void hardOk() {
        hardScore = Math.max(0.0, hardScore - setting("reward", 0.02));
    }

    private void aimBad(String info) {
        aimScore += 1.0;
        data.debug("&7autoanchor: " + info + " (" + round(aimScore) + ")");
        if (aimScore > setting("aimMaxBuffer", 3.0)) {
            aimScore = 0.0;
            fail(info);
        }
    }

    private void aimOk() {
        aimScore = Math.max(0.0, aimScore - setting("aimDecay", 0.05));
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
