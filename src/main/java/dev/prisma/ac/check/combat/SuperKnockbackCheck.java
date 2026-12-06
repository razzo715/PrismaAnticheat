package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;

/**
 * CHECK - SuperKnockback / automatic sprint reset (0.12).
 *
 * <h3>Why the trick exists</h3>
 * The sprint hit (more knockback) only counts if the SERVER believes you are
 * sprinting. The sprint hit turns sprint off on the server; the vanilla
 * client holding the sprint key turns it back on in the same tick WITHOUT
 * telling the server (from its point of view it never changed), so the next
 * hit is normal. To get full knockback again sprint has to restart (a STOP
 * and then a START): the humans' W-tap. The "SuperKnockback" / "WTap" modules
 * do it on their own.
 *
 * <h3>A and B - the vanilla rule (deterministic)</h3>
 * The client sends the sprint state once per tick, in
 * LocalPlayer.sendPosition, right before the movement; hits are sent
 * earlier, in handleKeybinds. So, between one boundary (movement or tick end)
 * and the next:
 * <ul>
 *   <li><b>A</b>: at most ONE sprint command. Two in a row without a
 *       movement or a tick end in between are handcrafted packets;</li>
 *   <li><b>B</b>: a sprint command cannot come BEFORE a hit.</li>
 * </ul>
 * LiquidBounce 0.40 SuperKnockback "Packet" (the default mode) sends
 * STOP, START, STOP, START right before the hit: A and B together, on every
 * hit. Only native 1.21.2+ clients (real tick end), not Bedrock, not
 * on vehicles.
 *
 * <h3>C - SprintTap (statistical)</h3>
 * The "SprintTap" mode sends nothing strange: in the hit tick it
 * releases the sprint key (also in PLAYER_INPUT), the client sends
 * STOP, and 1-2 ticks later it presses it again (START). A human can do the same
 * with the sprint key (releasing and re-pressing it around the hit), but for it
 * to work they must release it BEFORE the hit tick reads the keys: they
 * release it a few ms before the click or together with it, and the tick in which
 * the release shows up depends on the click's phase within the tick (random). The
 * module ALWAYS releases it in the exact hit tick. An "attempt" is a release
 * of the sprint key from 3 ticks before to 2 ticks after a sprint hit,
 * with the forward key held; "robotic" if the release and the STOP fall in the
 * hit tick and the START 1-2 ticks later. All attempts robotic over
 * {@code windowC} = module. Whoever also releases the forward key does a W-tap
 * and does not count.
 *
 * <h3>What CANNOT be seen</h3>
 * The "WTap" mode releases the forward key 0-1 ticks after the hit for
 * 1-2 ticks: it is exactly the W-tap of a skilled human (the human also starts it
 * in the hit tick or in the one after, depending on the click's
 * phase). No packet tells it apart: it is not judged.
 */
public final class SuperKnockbackCheck extends Check {

    private static final long NONE = Long.MIN_VALUE / 4;

    // ---- A e B ----
    private int sprintsSinceBoundary;
    private boolean flaggedThisTick;

    // ---- C ----
    private boolean sprintKey;
    private boolean sprintKeyKnown;
    private boolean forwardHeld;
    private long lastSprintHit = NONE;
    private long lastAttackTick = NONE;
    private long pendingDrop = NONE;
    private Attempt open;
    private double bufferC;
    private int attemptsC;
    private int roboticC;

    // ---- bench statistics ----
    private int totalAttempts;
    private int totalRobotic;

    public SuperKnockbackCheck(PlayerData data) {
        super(data, "Combat", "superknockback");
    }

    /** A release of the sprint key around a sprint hit. */
    private static final class Attempt {
        final long hit;
        final long drop;
        long stop = NONE;
        long start = NONE;
        boolean broken;

        Attempt(long hit, long drop) {
            this.hit = hit;
            this.drop = drop;
        }
    }

    /** Netty thread: the client can be judged (real tick end, not Bedrock, not on a vehicle). */
    private boolean judgeable() {
        return data.supportsTickEnd() && data.isModernClient() && !data.isBedrockClient()
                && !data.isInVehicle();
    }

    // =====================================================================
    //  Inputs (Netty thread)
    // =====================================================================

    /** PLAYER_INPUT (1.21.2+): the forward key and the sprint key. */
    public void onInput(float forward, boolean sprint) {
        long w = data.getClientTick();
        boolean fwd = forward > 0f;
        if (open != null && !fwd) {
            // they also released the forward key: it is a W-tap, not judged
            open.broken = true;
        }
        forwardHeld = fwd;
        if (sprintKeyKnown && sprintKey && !sprint && fwd) {
            onSprintKeyDrop(w);
        }
        sprintKey = sprint;
        sprintKeyKnown = true;
    }

    private void onSprintKeyDrop(long w) {
        if (open != null) {
            return;
        }
        if (lastSprintHit != NONE && w - lastSprintHit >= 0
                && w - lastSprintHit <= (long) setting("lateDrop", 2.0)) {
            open = new Attempt(lastSprintHit, w);
        } else {
            // maybe the hit is coming shortly (the human releases first)
            pendingDrop = w;
        }
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        switch (signal.getType()) {
            case SPRINT_STATE:
                onSprintCommand(signal.getValue() == 1);
                break;
            case ATTACK:
                onAttackPacket();
                break;
            case MOVE:
                sprintsSinceBoundary = 0;
                break;
            case TICK_END:
                onTickEnd();
                break;
            default:
                break;
        }
    }

    private void onSprintCommand(boolean start) {
        long w = data.getClientTick();
        if (judgeable() && isEnabled()) {
            sprintsSinceBoundary++;
            if (sprintsSinceBoundary >= 2 && !flaggedThisTick) {
                flaggedThisTick = true;
                increaseBuffer(1.0, setting("maxBuffer", 2.0), "A: " + sprintsSinceBoundary
                        + dev.prisma.ac.gui.Lang.t(" comandi di sprint senza un movimento in mezzo (il vanilla ne manda uno per tick)", " sprint commands without a movement in between (vanilla sends one per tick)"));
            }
        }
        if (open != null) {
            if (!start && open.stop == NONE) {
                open.stop = w;
            } else if (start && open.stop != NONE && open.start == NONE) {
                open.start = w;
                resolve(open);
                open = null;
            }
        }
    }

    private void onAttackPacket() {
        long w = data.getClientTick();
        if (judgeable() && isEnabled() && sprintsSinceBoundary >= 1 && !flaggedThisTick) {
            flaggedThisTick = true;
            increaseBuffer(1.0, setting("maxBuffer", 2.0),
                    dev.prisma.ac.gui.Lang.t("B: comando di sprint prima del colpo nello stesso tick (SuperKnockback a pacchetti)", "B: sprint command before the hit in the same tick (packet SuperKnockback)"));
        }
        if (w == lastAttackTick) {
            return;
        }
        lastAttackTick = w;
        if (!data.getContext().packetSprinting) {
            return;
        }
        lastSprintHit = w;
        if (open == null && pendingDrop != NONE && forwardHeld
                && w - pendingDrop <= (long) setting("earlyDrop", 3.0)) {
            open = new Attempt(w, pendingDrop);
        }
        pendingDrop = NONE;
    }

    private void onTickEnd() {
        // the counter has already advanced: this is the tick being closed
        long closed = data.getClientTick() - 1;
        if (!flaggedThisTick && judgeable()) {
            decreaseBuffer(setting("decay", 0.001));
        }
        sprintsSinceBoundary = 0;
        flaggedThisTick = false;
        if (pendingDrop != NONE && closed - pendingDrop > (long) setting("earlyDrop", 3.0)) {
            pendingDrop = NONE;
        }
        if (open != null && closed - open.hit >= (long) setting("maxResetTicks", 10.0)) {
            // sprint did not restart in time: failed attempt (not robotic)
            resolve(open);
            open = null;
        }
    }

    // =====================================================================
    //  C
    // =====================================================================

    private void resolve(Attempt a) {
        if (a.broken || !judgeable() || !isEnabled()) {
            return;
        }
        boolean robotic = a.drop == a.hit && a.stop == a.hit && a.start != NONE
                && a.start - a.hit >= 1 && a.start - a.hit <= 2;
        totalAttempts++;
        attemptsC++;
        if (robotic) {
            totalRobotic++;
            roboticC++;
        }
        int window = Math.max(4, (int) setting("windowC", 20.0));
        if (attemptsC < window) {
            return;
        }
        int robots = roboticC;
        attemptsC = 0;
        roboticC = 0;
        if (robots >= (int) setting("minRoboticC", 20.0)) {
            bufferC += 1.0;
            if (bufferC > setting("maxBufferC", 1.5)) {
                bufferC = 0.0;
                fail(dev.prisma.ac.gui.Lang.t("C: sprint tolto nel tick esatto del colpo e rimesso dopo 1-2 tick in ", "C: sprint dropped on the exact tick of the hit and restored after 1-2 ticks in ") + robots
                        + dev.prisma.ac.gui.Lang.t(" reset su ", " resets out of ") + window + dev.prisma.ac.gui.Lang.t(" (SprintTap automatico)", " (automatic SprintTap)"));
            }
        } else {
            bufferC = Math.max(0.0, bufferC - setting("rewardC", 0.5));
        }
    }

    /** For the bench: {C attempts, of which robotic}. */
    public int[] getStats() {
        return new int[]{totalAttempts, totalRobotic};
    }
}
