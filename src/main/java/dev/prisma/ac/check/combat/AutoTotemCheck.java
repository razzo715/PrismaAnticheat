package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.platform.PlayerHandle;

/**
 * CHECK - Auto Totem.
 *
 * Auto totem puts a totem back in the offhand as soon as the old one
 * pops (or as soon as the hand is left empty), faster than a person could
 * notice. Three checks, from the most passive to the most active.
 *
 * <h3>A - reaction after the pop</h3>
 * When the totem pops, the server sends the client the animation and the
 * empty hand; right after, a "marked" PING goes out. Its PONG tells the
 * moment at which the client SAW the empty hand. From there we measure how
 * long the offhand takes to become a totem again: a person, even a very
 * fast one with the F key, is above 150 ms; a stock auto totem is at 0-50.
 * The ping does not enter the calculation, because it is measured from the
 * PONG.
 *
 * <h3>B - totem placed with the inventory "closed"</h3>
 * In vanilla, when you open the inventory the client releases all movement
 * keys (and since 1.21.2 it declares this to the server). A click that puts
 * something in the offhand while the client still declares it is pressing
 * forward/back/sideways/jump is a click made WITHOUT the screen open:
 * exactly what auto totems do.
 *
 * <h3>C - the test (your idea)</h3>
 * If A or B make the player suspicious, the anticheat TAKES the totem out
 * of their offhand and moves it into the inventory. A person does not
 * notice for a while; an auto totem puts it back immediately. If it returns
 * to the hand within {@code challengeReactionMs} from when the client saw
 * the empty hand (always measured with the marked PING), it is an outright
 * flag.
 * <p>
 * Protections, because the test must NEVER cost an honest player their life:
 * <ul>
 *   <li>if the player dies during the test, the server resurrects them
 *       anyway and consumes the moved totem (they pay as if they had it in
 *       hand): see {@link #protectFromDeath()};</li>
 *   <li>once the test is over, if the hand is still empty, the totem goes
 *       back to its place by itself;</li>
 *   <li>one test every {@code challengeCooldownMs}, only if there is a free
 *       slot in the inventory, never in creative or spectator.</li>
 * </ul>
 */
public final class AutoTotemCheck extends Check {


    // --- A: window after the pop ---
    private long popAt;
    private int popMarker;
    private boolean popMarkerPending;

    // --- B: offhand click with the movement keys pressed (from Netty) ---
    private volatile long movingOffhandClickAt;

    // --- C: the test ---
    private boolean challengeActive;
    private long challengeAt;
    private int challengeMarker;
    private int challengeSlot = -1;
    private long lastChallenge;
    private boolean challengeWanted;

    private boolean offhandWasTotem;

    public AutoTotemCheck(PlayerData data) {
        super(data, "Combat", "autototem");
    }

    // ------------------------------------------------------------------
    // Inputs
    // ------------------------------------------------------------------

    /** NETTY: a click that touches the offhand; {@code movingKeys} from the input packet. */
    public void onOffhandClick(boolean movingKeys) {
        if (movingKeys) {
            movingOffhandClickAt = dev.prisma.ac.util.Clock.millis();
        }
    }

    /** MAIN THREAD: the totem has just popped (EntityResurrectEvent not cancelled). */
    public void onTotemPop() {
        popAt = dev.prisma.ac.util.Clock.millis();
        popMarker = 0;
        // The PING must be sent on the NEXT tick: the server ships the empty hand
        // at tick end, and the PING has to travel behind it.
        popMarkerPending = true;
    }

    /**
     * MAIN THREAD, from EntityResurrectEvent: the player is about to die without
     * a totem in hand. If it is because the test took it away, the player is
     * saved and the moved totem is consumed.
     *
     * @return true if the caller must cancel the death (uncancel).
     */
    public boolean protectFromDeath() {
        if (!challengeActive) {
            return false;
        }
        PlayerHandle player = data.getHandle();
        if (player == null) {
            return false;
        }
        if (challengeSlot >= 0) {
            player.consumeTotem(challengeSlot);
        }
        endChallenge(false);
        return true;
    }

    // ------------------------------------------------------------------
    // Every tick (main thread)
    // ------------------------------------------------------------------

    /** MAIN THREAD, once per tick. */
    public void tick(PlayerHandle player) {
        if (!isEnabled()) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        boolean offhandTotem = player.offhandTotem();

        // The marked PING after the pop, on the tick following the pop.
        if (popMarkerPending) {
            popMarkerPending = false;
            popMarker = data.getTransactions().sendMarker();
        }

        // --- A: the totem comes back after the pop ---
        if (popAt > 0L) {
            if (offhandTotem && !offhandWasTotem) {
                long reaction = reaction(player, popMarker, popAt, now);
                if (reaction < 0L) {
                    // The marked PING has not come back, and not because of speed:
                    // without a measurement it is not judged.
                    popAt = 0L;
                } else if (reaction <= (long) setting("reactionMs", 100.0)) {
                    increaseBuffer(1.0, setting("maxBuffer", 1.0),
                            dev.prisma.ac.gui.Lang.t("A: totem rimesso ", "A: totem put back ") + reaction + dev.prisma.ac.gui.Lang.t(" ms dopo il pop", " ms after the pop"));
                    challengeWanted = true;
                } else {
                    if (reaction <= (long) setting("challengeTriggerMs", 250.0)) {
                        challengeWanted = true;
                    }
                    decreaseBuffer(setting("reward", 0.25));
                }
                popAt = 0L;
            } else if (now - popAt > 3000L) {
                popAt = 0L;
            }
        }

        // --- B: totem put in the offhand with the inventory "closed" ---
        if (offhandTotem && !offhandWasTotem && now - movingOffhandClickAt < 300L) {
            increaseBuffer(1.0, setting("maxBuffer", 1.0),
                    dev.prisma.ac.gui.Lang.t("B: totem messo nella mano sinistra mentre si muoveva (inventario chiuso)", "B: totem put in the offhand while moving (inventory closed)"));
            challengeWanted = true;
            movingOffhandClickAt = 0L;
        }

        // --- C: the test in progress ---
        if (challengeActive) {
            if (offhandTotem) {
                long reaction = reaction(player, challengeMarker, challengeAt, now);
                if (reaction >= 0L && reaction <= (long) setting("challengeReactionMs", 300.0)) {
                    // A single case is enough (buffer 1 = triggers immediately).
                    increaseBuffer(setting("challengeWeight", 2.0), setting("challengeMaxBuffer", 1.0),
                            dev.prisma.ac.gui.Lang.t("C: totem tolto dall'anticheat e rimesso in ", "C: totem removed by the anticheat and put back in ") + reaction + " ms");
                }
                endChallenge(false);
            } else if (now - challengeAt > (long) setting("challengeWindowMs", 3000.0)) {
                endChallenge(true);
            }
        } else if (challengeWanted && offhandTotem) {
            challengeWanted = false;
            startChallenge(player, now);
        }

        offhandWasTotem = player.offhandTotem();
    }

    // ------------------------------------------------------------------
    // The test
    // ------------------------------------------------------------------

    private void startChallenge(PlayerHandle player, long now) {
        if (setting("challenge", 1.0) < 0.5
                || now - lastChallenge < (long) setting("challengeCooldownMs", 30000.0)
                || player.isCreativeOrSpectator() || player.hasBypass()) {
            return;
        }
        // A free slot in the main inventory (not the hotbar: to put it back by hand you have to open the
        // inventory, as in vanilla). The inventory goes out IMMEDIATELY; the marked PING goes out behind it, and
        // its PONG tells when the client saw the empty hand.
        int free = player.stashOffhandTotem();
        if (free < 0) {
            return;
        }
        challengeMarker = data.getTransactions().sendMarker();
        challengeSlot = free;
        challengeAt = now;
        lastChallenge = now;
        challengeActive = true;
        data.debug(dev.prisma.ac.gui.Lang.t("&7autototem: prova avviata, totem spostato nello slot ", "&7autototem: test started, totem moved to slot ") + free);
    }

    /** End of the test; with {@code restore} the totem goes back to the hand if the hand is empty. */
    private void endChallenge(boolean restore) {
        if (restore && challengeSlot >= 0) {
            PlayerHandle player = data.getHandle();
            if (player != null) {
                player.restoreTotem(challengeSlot);
            }
        }
        challengeActive = false;
        challengeSlot = -1;
    }

    /**
     * Reaction time measured from the PONG of the marked PING (that is, from
     * when the client SAW the change). If the PONG is not there yet:
     * <ul>
     *   <li>if less than one ping has passed since the change, the client acted
     *       BEFORE it could see it: reaction 0;</li>
     *   <li>otherwise the PING was lost for other reasons: -1, not
     *       judged.</li>
     * </ul>
     */
    private long reaction(PlayerHandle player, int marker, long changedAt, long now) {
        long seen = marker == 0 ? 0L : data.getTransactions().markerAckTime(marker);
        if (seen > 0L) {
            return Math.max(0L, now - seen);
        }
        long ping = Math.max(0, player.ping());
        return now - changedAt <= ping + 100L ? 0L : -1L;
    }

    public boolean isChallengeActive() {
        return challengeActive;
    }
}
