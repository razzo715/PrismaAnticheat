package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;

/**
 * CHECK - MultiAction (0.12.1): two actions at once that the vanilla client cannot do.
 *
 * The client's key loop (Minecraft.handleKeybinds and continueAttack) does one thing at a time:
 * <ul>
 *   <li>while USING an item (eating, drinking, shield raised, bow drawn, spear charging) attack
 *       clicks are thrown away: no hits, no spear stab, and continueAttack does not dig;</li>
 *   <li>while DIGGING a block, startUseItem checks gameMode.isDestroying() and returns: no
 *       placements, no item use, no right click on entities.</li>
 * </ul>
 * LiquidBounce "MultiActions" removes exactly these checks (ATTACKING_WHILE_USING,
 * BREAKING_WHILE_USING, PLACING_WHILE_BREAKING); KillAura with AutoBlock and MultiActions hits
 * with the shield raised instead of lowering it before each hit.
 *
 * <h3>A - hit while using an item (main thread)</h3>
 * Judged in the damage event, which the server fires while processing the hit packet: the server's
 * "item in use" state is the one at that point of the packet queue. A release
 * (RELEASE_USE_ITEM) or a slot change sent before the hit have already been processed.
 * The client never stops using an item without telling the server: food finishes when the server
 * event arrives, the shield broken by an axe and the removed item are decided by the server. Conversely,
 * the server can start a use that the client rejected (hunger that does not match, different
 * item): this is why it is judged only after {@code ping + useGraceMs} from the start of the use, when
 * the client has already received the server state (LocalPlayer copies it from the entity data).
 * The hit is cancelled immediately ({@code cancel}).
 *
 * <h3>B - digging while using an item (main thread)</h3>
 * The same check on the left click on a block (START_DESTROY_BLOCK). Alert only: cancelling
 * a dig leaves a ghost block on the client (see handnoclip B).
 *
 * <h3>C - placement or use while digging (network thread, 1.21.2+)</h3>
 * While digging, the vanilla client sends a swing EVERY tick (continueAttack, after the tick's
 * clicks). A dig starts with START; it is still in progress if at every following tick end there was
 * a swing and no ABORT, STOP or another START arrived. A placement, a use in the air or a
 * right click on an entity in tick T, with the dig started at the latest in T-2 and the swing in
 * T-1, is impossible. The START tick is not enough: a block that breaks on the first hit does not
 * leave the client "digging", and on the next tick it can already place. In creative it is not judged
 * (blocks break instantly and the swing continues for the delay between one block and the next).
 *
 * Excluded: Bedrock (the proxy writes the packets) and 1.8 clients (ViaRewind's sword blocking).
 */
public final class MultiActionCheck extends Check {

    /** C: the dig in progress according to the packets (START without ABORT/STOP, swing every tick). */
    private boolean digging;
    private long digStartTick;
    /** C: the last tick (after the START one) closed with a main-hand swing. */
    private long digSwungThrough = Long.MIN_VALUE;
    private long lastSwingTick = Long.MIN_VALUE;
    private long lastStrikeTick = Long.MIN_VALUE;

    public MultiActionCheck(PlayerData data) {
        super(data, "Combat", "multiaction");
    }

    private boolean judged() {
        return isEnabled() && !data.isBedrockClient() && !data.isLegacyCombatClient();
    }

    /**
     * A and B: the server has seen the item in use long enough that the client is necessarily using it.
     * {@code usingSince} = first server sample with the item in use (0 = not seen),
     * {@code lastUsePacket} = last USE_ITEM from the client.
     */
    public boolean certainlyUsing(boolean serverUsing, long usingSince, long lastUsePacket, long now) {
        if (!serverUsing || usingSince <= 0L) {
            return false;
        }
        long window = Math.max(0, data.getTransactionPing()) + (long) setting("useGraceMs", 150.0);
        return now - usingSince > window && now - lastUsePacket > window;
    }

    /**
     * A (main thread, damage event): true = the hit must be cancelled. The charging spear (1.21.11) hits
     * WHILE in use: that damage is dealt by the server (KineticWeapon, stabAttack), without a hit packet.
     */
    public boolean onAttack(boolean serverUsing, long usingSince, long lastUsePacket, long now, String item) {
        if (!judged() || item.endsWith("spear")) {
            return false;
        }
        if (!certainlyUsing(serverUsing, usingSince, lastUsePacket, now)) {
            decreaseBuffer(setting("reward", 0.05));
            return false;
        }
        increaseBuffer(1.0, setting("maxBuffer", 1.0), dev.prisma.ac.gui.Lang.t("A: colpo mentre usa ", "A: hit while using ") + item + dev.prisma.ac.gui.Lang.t(" (da ", " (for ")
                + (now - usingSince) / 50L + dev.prisma.ac.gui.Lang.t(" tick)", " ticks)"));
        return setting("cancel", 1.0) >= 0.5;
    }

    /** B (main thread, left click on a block). */
    public void onDigStart(boolean serverUsing, long usingSince, long lastUsePacket, long now, String item) {
        if (!judged() || !certainlyUsing(serverUsing, usingSince, lastUsePacket, now)) {
            return;
        }
        increaseBuffer(1.0, setting("maxBuffer", 1.0), dev.prisma.ac.gui.Lang.t("B: scava mentre usa ", "B: digging while using ") + item + dev.prisma.ac.gui.Lang.t(" (da ", " (for ")
                + (now - usingSince) / 50L + dev.prisma.ac.gui.Lang.t(" tick)", " ticks)"));
    }

    // ---------------------------------------------------------------- C (network thread)

    /** C: START (new dig), or ABORT/STOP (dig finished). */
    public void onDigPacket(boolean start) {
        if (start) {
            digging = true;
            digStartTick = data.getClientTick();
            digSwungThrough = Long.MIN_VALUE;
        } else {
            digging = false;
        }
    }

    /** C: main-hand swing. */
    public void onSwing() {
        lastSwingTick = data.getClientTick();
    }

    /** C: a hit on an entity also does the swing: from here on the swing no longer proves the dig. */
    public void onEntityAttack() {
        digging = false;
    }

    /** C: end of the client's tick {@code tick} (before the counter advances). */
    public void onTickEnd(long tick) {
        if (!digging || tick <= digStartTick) {
            return;
        }
        if (lastSwingTick == tick) {
            digSwungThrough = tick;
        } else {
            digging = false; // the client does not keep digging (block gone, key released, aiming elsewhere)
        }
    }

    /**
     * C: placement, use in the air or right click on an entity (network thread). true = it was definitely
     * digging: the server placement is cancelled for {@code placeBlockMs}.
     */
    public boolean onUse(String what) {
        if (!judged() || !data.supportsTickEnd() || data.getContext().creative || !digging) {
            return false;
        }
        long tick = data.getClientTick();
        if (digSwungThrough != tick - 1 || tick - 1 <= digStartTick) {
            return false;
        }
        // a right click also sends two packets (INTERACT_AT and INTERACT, or block and then use in the air): one
        // case per tick
        if (tick != lastStrikeTick) {
            lastStrikeTick = tick;
            increaseBuffer(1.0, setting("maxBuffer", 1.0), "C: " + what + dev.prisma.ac.gui.Lang.t(" mentre scava (da ", " while digging (for ")
                    + (tick - digStartTick) + dev.prisma.ac.gui.Lang.t(" tick)", " ticks)"));
        }
        if (setting("cancel", 1.0) >= 0.5) {
            long ms = (long) setting("placeBlockMs", 500.0);
            if (ms > 0L) {
                data.getMitigation().blockPlacing(ms, dev.prisma.ac.util.Clock.millis());
            }
            return true;
        }
        return false;
    }
}
