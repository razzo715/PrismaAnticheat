package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.TickTape;
import dev.prisma.ac.gui.Lang;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * CHECK - AutoWeapon and shield breaker: the weapon switched by reflex.
 *
 * <h3>What it catches</h3>
 * The AutoWeapon and "shield breaker" modules: when the opponent raises the shield the client switches to the axe,
 * hits (the shield is disabled) and goes back to the sword; one variant switches weapon only for the tick of the
 * hit and back right after.
 *
 * <h3>A - the reaction to the shield (statistical)</h3>
 * The client sees the raised shield from the entity data (the "using an item" flag of the living entity, with the
 * shield in that hand: the equipment the player received). Right after that packet goes out a marked PING follows
 * ({@code EspPacketListener}): its PONG says in which client tick the shield was seen. An attempt is the shield of
 * an opponent within {@code maxDistance}, in a fight, while the player holds something else and has an axe in the
 * hotbar. From the tick the shield was seen to the switch to the axe a person needs to see it, choose, press the key:
 * 3-4 ticks at the very least, every time different. The module answers in 0-1 tick ({@code maxReactionTicks}), or
 * with a fixed delay. Out of the last {@code window} attempts that end with a hit with the axe, {@code minRobotic}
 * fast ones make a flag; so do {@code sameWindow} attempts in a row with exactly the same delay (longer: a quick,
 * regular hand reacts in exactly 3 ticks two times in three). A switch made before the shield was seen is a hand's
 * (anticipation) and lowers the count; one made in the same tick the PONG came is seen in that tick (delay 0).
 *
 * <h3>B - the way back (statistical)</h3>
 * After the axe hit the module puts the previous slot back in the tick after, every time. Out of the last
 * {@code window} ways back, {@code returnMinRobotic} exactly one tick after the hit make a flag.
 *
 * <h3>C - slot change after the hit, in the same tick (deterministic)</h3>
 * In the vanilla tick the keys 1-9 are handled before the clicks, and since 1.21.4 the selected slot is sent before
 * the attack ({@link TickTape}): "hit, then slot change" between two tick ends does not exist. The silent swap does
 * exactly that (weapon, hit, previous slot in the same tick). Only native 1.21.4 - 1.21.11 clients with the tick end
 * ({@code tickOrder} 0 turns it off behind ViaVersion, which makes old clients look native); Bedrock excluded. The
 * hits on end crystals are left to {@code autocrystal} B. A case raises the score by 1, flags from the second
 * ({@code maxBuffer} 1); every clean tick with a hit takes {@code reward} off.
 * <p>
 * Alerts and punishments are off by default, no correction. THREADING: the player's network thread; the shield
 * comes from the packet send task of the same player.
 */
public final class AutoWeaponCheck extends Check {

    /** A raised shield seen (or about to be seen) by the client. */
    private static final class Attempt {
        final int marker;
        final long shownMs;
        long seenWindow = -1L;

        Attempt(int marker, long shownMs) {
            this.marker = marker;
            this.shownMs = shownMs;
        }
    }

    private final Map<Integer, Attempt> attempts = new HashMap<>();
    /** the switch to the axe waiting for its hit: entity, delay from the shield seen, the slot before, its window */
    private int switchTarget = Integer.MIN_VALUE;
    private int switchDelay;
    private int switchFrom = -1;
    private long switchWindow;
    /** after the axe hit: the slot to come back to and the window of the hit */
    private int returnTo = -1;
    private long hitWindow;

    private final int[] reactions = new int[32];
    private int reactionCount;
    private int reactionNext;
    private final int[] returns = new int[32];
    private int returnCount;
    private int returnNext;

    /** the client's window number (one per tick end) and its slot as the packets tell */
    private long window;
    private int slot = -1;

    private boolean hitThisTick;
    private boolean flaggedThisTick;
    private double score;

    /** Bench only: every sample {0 = reaction (A), 1 = way back (B), ticks}; -1 = switched before seeing it. */
    public static volatile java.util.function.Consumer<int[]> testSamples;

    public AutoWeaponCheck(PlayerData data) {
        super(data, "Combat", "autoweapon");
    }

    // =====================================================================
    //  the shield (from the send task of the entity data, or from the bench)
    // =====================================================================

    /**
     * The opponent {@code entityId} raised the shield, in the packet that just went out to this player, followed by
     * the marked PING {@code marker} (0: none, not judged).
     */
    public synchronized void onShieldShown(int entityId, int marker) {
        if (marker == 0 || !judgeAttempts()) {
            return;
        }
        int current = currentSlot();
        int axes = data.getContext().hotbarAxes;
        if (current < 0 || axes == 0 || isAxe(axes, current)) {
            return; // nothing to measure: no axe, or the axe already in hand
        }
        double[] at = data.getEntityView().displayCenter(entityId);
        if (at == null || Math.hypot(at[0] - data.getLastX(), at[2] - data.getLastZ()) > setting("maxDistance", 6.0)) {
            return;
        }
        if (attempts.size() >= 8) {
            attempts.clear();
        }
        attempts.put(entityId, new Attempt(marker, dev.prisma.ac.util.Clock.millis()));
    }

    /** The opponent lowered the shield: an attempt not answered yet ends without a sample. */
    public synchronized void onShieldLowered(int entityId) {
        attempts.remove(entityId);
    }

    // =====================================================================
    //  packets
    // =====================================================================

    @Override
    public synchronized void onPacketSignal(PacketSignal signal) {
        switch (signal.getType()) {
            case ATTACK:
                onAttack(signal.getValue());
                break;
            case SLOT_CHANGE:
                onSlot(signal.getValue());
                break;
            case TICK_END:
                endTick();
                break;
            default:
                break;
        }
    }

    private void onAttack(int target) {
        // C: a hit on another entity; a crystal hit is autocrystal's (B judges the slot after it)
        if (target != data.getEntityId() && !data.getAutoCrystalCheck().isCrystal(target)) {
            hitThisTick = true;
        }
        // A: the hit with the axe after the switch
        if (target == switchTarget && window - switchWindow <= (long) setting("hitTicks", 10.0)) {
            sample(0, switchDelay);
            returnTo = switchFrom;
            hitWindow = window;
            switchTarget = Integer.MIN_VALUE;
        }
    }

    private void onSlot(int newSlot) {
        int previous = currentSlot();
        // C: since 1.21.4 the slot never changes after a hit in the same tick
        if (hitThisTick && !flaggedThisTick && judgeTick()) {
            flaggedThisTick = true;
            hard(Lang.t("C: cambio slot dopo il colpo nello stesso tick (arma solo per il colpo)",
                    "C: slot change after the hit in the same tick (weapon only for the hit)"));
        }
        // B: the way back to the slot before the axe
        if (returnTo >= 0 && newSlot == returnTo) {
            sample(1, (int) Math.min(1000L, window - hitWindow));
            returnTo = -1;
        } else if (returnTo >= 0) {
            returnTo = -1; // to another slot: not the module's way back
        }
        // A: the switch to the axe while a shield is raised
        int axes = data.getContext().hotbarAxes;
        if (!attempts.isEmpty() && isAxe(axes, newSlot) && !isAxe(axes, previous)) {
            Attempt best = null;
            int bestId = Integer.MIN_VALUE;
            for (Map.Entry<Integer, Attempt> e : attempts.entrySet()) {
                if (best == null || e.getValue().shownMs > best.shownMs) {
                    best = e.getValue();
                    bestId = e.getKey();
                }
            }
            attempts.clear();
            if (best.seenWindow < 0 && data.getTransactions().markerAckTime(best.marker) > 0L) {
                // the PONG came earlier in this same window (before the slot change): seen in this tick
                best.seenWindow = window;
            }
            if (best.seenWindow < 0) {
                // switched before the client could see the shield: anticipation, a hand's
                sample(0, -1);
            } else {
                switchTarget = bestId;
                switchDelay = (int) Math.min(1000L, window - best.seenWindow);
                switchFrom = previous;
                switchWindow = window;
            }
        }
        slot = newSlot;
    }

    private void endTick() {
        // C
        if (hitThisTick && !flaggedThisTick && judgeTick()) {
            ok();
        }
        hitThisTick = false;
        flaggedThisTick = false;
        // A: the PONG of the marked PING came in this window: the client saw the shield here
        if (!attempts.isEmpty()) {
            long now = dev.prisma.ac.util.Clock.millis();
            Iterator<Attempt> it = attempts.values().iterator();
            while (it.hasNext()) {
                Attempt a = it.next();
                if (a.seenWindow < 0 && data.getTransactions().markerAckTime(a.marker) > 0L) {
                    a.seenWindow = window;
                }
                if (now - a.shownMs > (long) setting("attemptMs", 3000.0)) {
                    it.remove();
                }
            }
        }
        if (returnTo >= 0 && window - hitWindow > 40L) {
            returnTo = -1;
        }
        window++;
    }

    // =====================================================================
    //  the verdicts
    // =====================================================================

    private void sample(int kind, int ticks) {
        java.util.function.Consumer<int[]> sink = testSamples;
        if (sink != null) {
            sink.accept(new int[]{kind, ticks});
        }
        int n = Math.max(3, Math.min(reactions.length, (int) setting("window", 10.0)));
        if (kind == 0) {
            // the last reactions, newest at reactionNext - 1 (a ring of 32)
            reactions[reactionNext] = ticks;
            reactionNext = (reactionNext + 1) % reactions.length;
            reactionCount = Math.min(reactions.length, reactionCount + 1);
            int minRobotic = (int) setting("minRobotic", 7.0);
            int fast = 0;
            if (reactionCount >= n) {
                for (int i = 1; i <= n; i++) {
                    int d = reactions[(reactionNext - i + reactions.length) % reactions.length];
                    if (d >= 0 && d <= (int) setting("maxReactionTicks", 1.0)) {
                        fast++;
                    }
                }
            }
            // the same delay every time: over a longer window, a quick hand repeats its 3 ticks often
            int sameN = Math.max(n, Math.min(reactions.length, (int) setting("sameWindow", 20.0)));
            boolean same = reactionCount >= sameN;
            int first = reactions[(reactionNext - 1 + reactions.length) % reactions.length];
            for (int i = 1; same && i <= sameN; i++) {
                int d = reactions[(reactionNext - i + reactions.length) % reactions.length];
                same = d >= 0 && d == first;
            }
            if (fast >= minRobotic || same) {
                increaseBuffer(1.0, 0.5, fast >= minRobotic
                        ? Lang.t("A: ascia entro 1 tick dallo scudo visto in " + fast + " su " + n,
                        "A: axe within 1 tick of the shield seen in " + fast + " of " + n)
                        : Lang.t("A: ascia sempre " + first + " tick dopo lo scudo visto (" + sameN + " volte)",
                        "A: axe always " + first + " ticks after the shield was seen (" + sameN + " times)"));
                reactionCount = 0;
            }
        } else {
            returns[returnNext] = ticks;
            returnNext = (returnNext + 1) % n;
            returnCount = Math.min(n, returnCount + 1);
            if (returnCount < n) {
                return;
            }
            int robotic = 0;
            for (int i = 0; i < n; i++) {
                robotic += returns[i] == 1 ? 1 : 0;
            }
            if (robotic >= (int) setting("returnMinRobotic", 10.0)) {
                increaseBuffer(1.0, 0.5, Lang.t("B: slot di prima rimesso al tick dopo il colpo, " + robotic + " su " + n,
                        "B: previous slot back in the tick after the hit, " + robotic + " of " + n));
                returnCount = 0;
            }
        }
    }

    private static boolean isAxe(int axes, int hotbarSlot) {
        return hotbarSlot >= 0 && hotbarSlot < 9 && (axes & (1 << hotbarSlot)) != 0;
    }

    private int currentSlot() {
        return slot >= 0 ? slot : data.getTickTape().currentSlot();
    }

    /** A and B: in a fight, not Bedrock. */
    private boolean judgeAttempts() {
        return isEnabled() && !data.isBedrockClient() && data.isInCombat((long) setting("combatMs", 3000.0));
    }

    /** C: native 1.21.4 - 1.21.11 clients with the tick end: their packet order within the tick is verified. */
    private boolean judgeTick() {
        int protocol = data.getClientProtocol();
        return isEnabled() && !data.isBedrockClient() && data.supportsTickEnd()
                && protocol >= TickTape.PROTOCOL_1_21_4 && protocol <= TickTape.PROTOCOL_VERIFIED_MAX
                && setting("tickOrder", 1.0) >= 0.5;
    }

    /** A deterministic case: flags from the second one (maxBuffer 1). */
    private void hard(String info) {
        score += 1.0;
        data.debug("&7autoweapon: " + info);
        if (score > setting("maxBuffer", 1.0)) {
            score = 0.0;
            fail(info);
        }
    }

    private void ok() {
        score = Math.max(0.0, score - setting("reward", 0.02));
    }
}
