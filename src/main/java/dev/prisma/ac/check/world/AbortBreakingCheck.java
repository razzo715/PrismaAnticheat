package dev.prisma.ac.check.world;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;

/**
 * CHECK - AbortBreaking (0.12.1): a dig left open instead of aborted (LiquidBounce AbortBreaking, and the
 * nuker/fucker modes that cancel the same event).
 *
 * The vanilla client (MultiPlayerGameMode, Minecraft.continueAttack) digs like this:
 * <ul>
 *   <li>the click on a block sends START; if the block does not break on that first hit the client is
 *       "destroying" it and, every following tick with the key held on that block, continueDestroyBlock adds
 *       progress and the client sends a swing;</li>
 *   <li>as soon as continueAttack runs with the key released, or with the crosshair on air or on an entity,
 *       stopDestroyBlock sends ABORT and throws the progress away. Aiming at another block sends ABORT for the
 *       old one and START for the new one;</li>
 *   <li>when the progress reaches 1 it sends STOP and the block breaks.</li>
 * </ul>
 * LiquidBounce AbortBreaking cancels stopDestroyBlock: no ABORT, the progress stays. The player lets go, looks
 * around, fights, comes back to the block and finishes it from where they were, without a new START. The server
 * measures the time from the START, so the break is accepted.
 *
 * <h3>A - dig resumed after a pause, without a new START</h3>
 * A dig in progress (START, then a swing in each of the next 3 ticks and no hit: a block broken on the first hit
 * leaves nothing open) goes {@code minGap} client ticks without a swing, and during that pause the view turns ({@code minTurns}
 * rotation packets that move), then the swings start again and STOP arrives for the same block with no ABORT and
 * no START in between. The vanilla client stops calling continueAttack without ABORT only in three cases, all
 * excluded:
 * <ul>
 *   <li>a screen is open (chat, inventory, pause: handleKeybinds does not run). The view cannot turn with the
 *       mouse released: that is why the pause must contain real rotations;</li>
 *   <li>an item in use: impossible while destroying (startUseItem returns if isDestroying);</li>
 *   <li>a spear in hand (continueAttack skips PIERCING_WEAPON items): switching to it is a slot change, and a
 *       slot change during the dig is not judged. Neither is a teleport (forced rotation) or a vehicle (a boat
 *       turns its passenger).</li>
 * </ul>
 * A click in the air sets missTime (10 ticks without continueAttack): {@code minGap} 12 stays above it.
 *
 * <h3>B - hit on an entity with a dig open</h3>
 * The hit comes from startAttack, and in the same tick handleKeybinds calls continueAttack: the crosshair is on
 * the entity, not on the block, so stopDestroyBlock sends ABORT before the tick ends. A hit during a dig in
 * progress and a tick end without ABORT is the module (Bed Wars: dig the bed, fight, finish it). Excluded: the
 * spear (its attack returns before continueAttack does anything).
 *
 * Only 1.21.2+ clients (the tick end is the clock), not in creative or spectator, not Bedrock, not 1.8.
 * Category World: the mitigation cancels breaks and placements for a while.
 *
 * <h3>Creative and spectator</h3>
 * In creative the vanilla client breaks the block on START and is never "destroying": stopDestroyBlock sends neither
 * ABORT nor STOP, so a dig started there would stay open, and the hits after the return to survival would read as B.
 * No dig is followed in creative or spectator ({@code MovementContext.creative} holds both), and a mode change closes
 * the open one, in both directions. The mode is sampled on the main thread every 2 ticks, while the digs arrive on
 * the network thread: a START seen before the sample (late) is closed by the change before its 3 ticks confirm it;
 * the STARTs of a client that does not know the change yet (the sample early) are not followed for
 * {@link #MODE_GRACE_MS} plus the transaction ping after it. So for about 0.3 s after a mode change no dig is followed.
 */
public final class AbortBreakingCheck extends Check {

    /** The dig the client has open according to the packets: START without ABORT/STOP/another START. */
    private boolean open;
    private int digX;
    private int digY;
    private int digZ;
    private long startTick;
    /**
     * The dig is really in progress: a swing in each of the {@link #CONFIRM_TICKS} ticks after the START, with no hit.
     * One swing is not enough: a block broken on the first hit leaves nothing open, and the swing of the next tick
     * can be a hit or a click in the air (after which the client cannot click again for 10 ticks).
     */
    private boolean confirmed;
    private int confirmSwings;
    private static final int CONFIRM_TICKS = 3;
    /** Something the vanilla client could do without ABORT happened during this dig: A is not judged. */
    private boolean excused;

    private boolean swingThisTick;
    /** Ticks ended without a swing since the last one (the pause in progress), and the turns in it. */
    private int gapTicks;
    private int gapTurns;
    /** The longest pause long enough and with turns, closed by a swing (0 = none): A is judged on it at STOP. */
    private int pauseTicks;
    private int pauseTurns;

    /** B: tick of a hit on an entity with the dig open, waiting for the ABORT of the same tick. */
    private long hitTick = Long.MIN_VALUE;

    /** The last value of {@code creative} read (creative or spectator), and when it changed (ms, 0 = never). */
    private boolean lastCreative;
    private long modeChangedAt;
    /** After a mode change, the client may not know it yet: no START is followed for this long plus the ping. */
    private static final long MODE_GRACE_MS = 300L;

    public AbortBreakingCheck(PlayerData data) {
        super(data, "World", "abortbreaking");
    }

    private boolean judged() {
        return isEnabled() && data.supportsTickEnd() && !data.isBedrockClient() && !data.isLegacyCombatClient()
                && !data.getContext().creative;
    }

    /**
     * The game mode as the main thread last sampled it ({@code creative}: creative or spectator). A change closes the
     * open dig, whichever the direction.
     */
    private boolean syncMode() {
        boolean creative = data.getContext().creative;
        if (creative != lastCreative) {
            lastCreative = creative;
            modeChangedAt = dev.prisma.ac.util.Clock.millis();
            open = false;
            hitTick = Long.MIN_VALUE;
        }
        return creative;
    }

    /** START (true), ABORT or STOP (network thread, before the tick end). */
    public void onDig(String action, int x, int y, int z) {
        long tick = data.getClientTick();
        boolean creative = syncMode();
        switch (action) {
            case "START_DIGGING" -> {
                if (creative || dev.prisma.ac.util.Clock.millis() - modeChangedAt
                        < Math.max(0, data.getTransactionPing()) + MODE_GRACE_MS) {
                    open = false; // creative breaks on START and never closes the dig
                    return;
                }
                open = true;
                digX = x;
                digY = y;
                digZ = z;
                startTick = tick;
                confirmed = false;
                confirmSwings = 0;
                excused = data.recentlyTeleported() || data.isInVehicle();
                gapTicks = 0;
                gapTurns = 0;
                pauseTicks = 0;
                pauseTurns = 0;
            }
            case "CANCELLED_DIGGING" -> {
                open = false;
                hitTick = Long.MIN_VALUE;
            }
            case "FINISHED_DIGGING" -> {
                if (open && confirmed && x == digX && y == digY && z == digZ) {
                    judgeResume();
                }
                open = false;
            }
            default -> {
                // drop, release use, hand swap: not a dig
            }
        }
    }

    /** A: the STOP of the open dig. */
    private void judgeResume() {
        if (!judged() || excused || data.recentlyTeleported()) {
            return;
        }
        if (pauseTicks == 0) {
            decreaseBuffer(setting("reward", 0.05));
            return;
        }
        increaseBuffer(1.0, setting("maxBuffer", 1.0), dev.prisma.ac.gui.Lang.t("A: scavo ripreso dopo ", "A: dig resumed after ")
                + pauseTicks + dev.prisma.ac.gui.Lang.t(" tick di pausa (", " ticks of pause (") + pauseTurns
                + dev.prisma.ac.gui.Lang.t(" rotazioni) e finito senza ABORT ne' un nuovo START",
                " rotations) and finished without ABORT or a new START"));
    }

    /** Main-hand swing. */
    public void onSwing() {
        swingThisTick = true;
    }

    /** B: hit on an entity (INTERACT_ENTITY ATTACK). */
    public void onEntityAttack() {
        syncMode();
        if (open && confirmed) {
            hitTick = data.getClientTick();
        } else {
            open = false; // a dig not yet confirmed: the swings that follow could be hits, not digging
        }
    }

    /** Slot change or hand swap: the item that digs changes (and the spear stops continueAttack). */
    public void onSlotChange() {
        if (open) {
            excused = true;
        }
    }

    @Override
    public void onRotation(RotationUpdate update) {
        // the movement packet comes after the swing of its tick: in the tick that resumes the dig it is not a pause
        if (open && confirmed && gapTicks > 0 && !swingThisTick) {
            gapTurns++;
        }
    }

    /** End of the client's tick {@code tick} (before the counter advances). */
    public void onTickEnd(long tick) {
        boolean swung = swingThisTick;
        swingThisTick = false;
        syncMode();
        if (open && hitTick == tick) {
            hitTick = Long.MIN_VALUE;
            judgeHit();
        }
        if (!open) {
            return;
        }
        if (!confirmed) {
            if (tick > startTick) {
                if (swung && tick == startTick + 1 + confirmSwings) {
                    confirmed = ++confirmSwings >= CONFIRM_TICKS;
                } else {
                    open = false; // broken on the first hit, or the client is not holding the key: nothing open
                }
            }
            return;
        }
        if (swung) {
            if (gapTicks > 0 && gapTicks >= (int) setting("minGap", 12.0) && gapTurns >= (int) setting("minTurns", 2.0)
                    && gapTicks > pauseTicks) {
                pauseTicks = gapTicks;
                pauseTurns = gapTurns;
            }
            gapTicks = 0;
            gapTurns = 0;
        } else {
            gapTicks++;
            if (data.recentlyTeleported() || data.isInVehicle()) {
                excused = true;
            }
        }
    }

    /** B: the hit tick ended without ABORT. */
    private void judgeHit() {
        if (!judged()) {
            return;
        }
        dev.prisma.ac.data.MovementContext c = data.getContext();
        if (PlayerData.acceptStab(c.heldSpear, c.spearSeenAt, dev.prisma.ac.util.Clock.millis(), false)) {
            return; // the spear: continueAttack does nothing, no ABORT in vanilla either
        }
        increaseBuffer(1.0, setting("maxBuffer", 1.0), dev.prisma.ac.gui.Lang.t("B: colpo a un'entita' con lo scavo aperto (",
                "B: hit an entity with a dig open (") + (data.getClientTick() - startTick)
                + dev.prisma.ac.gui.Lang.t(" tick), senza ABORT", " ticks), without ABORT"));
    }
}
