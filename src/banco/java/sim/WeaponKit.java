package sim;

import java.util.Random;

/**
 * the sword (slot 0) and the axe (slot 1) of AuraSim's shield profiles, and how each one reacts when the
 * client sees the opponent's shield go up.
 * <ul>
 *   <li>{@link Mode#HUMAN}: 200-400 ms after seeing it switches to the axe, clicks when on the target 1-3 ticks
 *       later, goes back to the sword 3-12 ticks after the hit; one raise in five it anticipates (switches as the
 *       shield goes up, before seeing it).</li>
 *   <li>{@link Mode#HUMAN_STRESS}: 150 +- 25 ms, always the axe; back 4-15 ticks after the hit.</li>
 *   <li>{@link Mode#BREAKER}: 0-1 tick after seeing it, the hit as soon as on the target, back in the tick after.</li>
 *   <li>{@link Mode#BREAKER_DELAY}: a fixed delay of 3 or 4 ticks (per session), back in the tick after.</li>
 *   <li>{@link Mode#SILENT}: axe, hit and sword in the same tick.</li>
 * </ul>
 */
final class WeaponKit {

    enum Mode { HUMAN, HUMAN_STRESS, BREAKER, BREAKER_DELAY, SILENT }

    final Mode mode;
    private final Random r;
    private final int fixedDelay;

    /** the client's selected slot */
    private int slot;
    private boolean seen;
    private long switchAt = -1L;
    private long clickAt = -1L;
    private boolean hitPending;
    private long backAt = -1L;

    WeaponKit(Mode mode, Random r) {
        this.mode = mode;
        this.r = r;
        this.fixedDelay = 3 + r.nextInt(2);
    }

    /** The server raised the shield (the client cannot know yet): the human may switch now, by anticipation. */
    void onServerRaise(long tick) {
        if (mode == Mode.HUMAN && slot == 0 && switchAt < 0 && r.nextDouble() < 0.2) {
            switchAt = tick + 1;
        }
    }

    /** At the start of the client tick: does the client see the shield raised now? */
    void see(boolean shield, long tick) {
        if (shield && !seen) {
            seen = true;
            if (slot == 0 && switchAt < 0) {
                switchAt = tick + switch (mode) {
                    case HUMAN -> Math.round((200.0 + r.nextDouble() * 200.0) / 50.0);
                    case HUMAN_STRESS -> Math.max(1L, Math.round((150.0 + r.nextGaussian() * 25.0) / 50.0));
                    case BREAKER -> r.nextInt(2);
                    case BREAKER_DELAY -> fixedDelay;
                    case SILENT -> 0L;
                };
            }
        } else if (!shield && seen) {
            seen = false;
            if (slot == 0) {
                switchAt = -1L; // lowered before the switch: nothing to do
            }
        }
    }

    /** Before the click of {@code tick}: the slot to send first, or -1. */
    int preClick(long tick) {
        if (backAt >= 0 && tick >= backAt && slot == 1) {
            slot = 0;
            backAt = -1L;
            return 0;
        }
        if (mode != Mode.SILENT && switchAt >= 0 && tick >= switchAt && slot == 0) {
            slot = 1;
            switchAt = -1L;
            hitPending = true;
            clickAt = tick + (mode == Mode.HUMAN ? 1 + r.nextInt(3) : mode == Mode.HUMAN_STRESS ? 1 + r.nextInt(2) : 0);
            return 1;
        }
        return -1;
    }

    /** true if this tick it clicks on the target as soon as the crosshair is on it. */
    boolean wantsHit(long tick) {
        return hitPending ? tick >= clickAt : mode == Mode.SILENT && switchAt >= 0 && tick >= switchAt;
    }

    /**
     * After the click of {@code tick}: {slot before the hit, slot after it} for the silent swap, or null; otherwise it
     * plans the way back.
     */
    int[] afterClick(long tick, boolean attacked) {
        if (!attacked) {
            return null;
        }
        if (mode == Mode.SILENT && switchAt >= 0 && slot == 0) {
            switchAt = -1L;
            return new int[]{1, 0};
        }
        if (hitPending) {
            hitPending = false;
            backAt = tick + switch (mode) {
                case HUMAN -> 3 + r.nextInt(10);
                case HUMAN_STRESS -> 4 + r.nextInt(12);
                default -> 1;
            };
        }
        return null;
    }
}
