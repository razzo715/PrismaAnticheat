package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;

/**
 * CHECK - No Saddle (steering a mount that can't be steered).
 *
 * In vanilla the client sends the vehicle's position (VEHICLE_MOVE) ONLY if
 * it is the one steering it. And steering requires:
 * <ul>
 *   <li>horse, donkey, mule, camel, undead horses: the saddle;</li>
 *   <li>pig: the saddle AND the carrot on a stick in hand;</li>
 *   <li>strider: the saddle AND the warped fungus on a stick in hand;</li>
 *   <li>happy ghast: the harness;</li>
 *   <li>llama: never (it can be ridden but not steered);</li>
 *   <li>boats and rafts: whoever sits in front; minecarts: nobody.</li>
 * </ul>
 * "no saddle" / "entity control" cheats make the client steer anyway:
 * the client starts sending VEHICLE_MOVE for a mount that the
 * server knows it can't steer. A vanilla client, in that
 * situation, doesn't send a single one.
 *
 * The main thread samples every tick whether the player CAN steer their
 * vehicle (saddle, item in hand, front seat). Here we count the
 * steering packets that arrived while they couldn't. Exempt: the first second in
 * the saddle and half a second after losing control (item switch,
 * saddle removed): the main thread's state arrives one tick late.
 * Vehicles the plugin doesn't know (future mobs) are not judged.
 *
 * <h3>The stick in the hotbar</h3>
 * For a pig or a strider the item in hand is the slot the client selects, and
 * the main thread's sample lags its packets: the server handles a slot change
 * between two of its ticks and samples at the start of the next one, while
 * here the moves are judged as they arrive. Scrolling back to the stick, the
 * client sends the slot change and then, in the same tick, the move that
 * steers with it: the move arrived with the old sample, one count each time
 * the player came back after more than half a second (or every time, when the
 * stick stayed selected for less than a server tick and no sample saw it). So:
 * <ul>
 *   <li>a move is exempt when the slot of the packets ({@code TickTape})
 *       holds the stick, according to the hotbar the main thread sampled
 *       ({@link MovementContext#vehicleStickSlots});</li>
 *   <li>a number key moves the selection inside the client's tick, after
 *       that tick sent its slot change: the move of that tick already steers
 *       with the stick, and its slot change opens the next tick. When another
 *       hotbar slot holds the stick, the verdict waits for the next slot
 *       change: if it selects the stick and stays until the tick ends (or the
 *       next move), the move is exempt, otherwise it counts.</li>
 * </ul>
 * Without the stick in the hotbar (or without the saddle, or behind someone
 * else) every move counts as before. Not covered, as before: a client that
 * selects the stick between its moves (the server sees it holding the stick
 * half the time).
 */
public final class NoSaddleCheck extends Check {

    /** Bits 0-8 of {@link MovementContext#vehicleStickSlots}: the hotbar. */
    private static final int HOTBAR = 0x1FF;
    /** Bit 9: the off hand. */
    private static final int OFF_HAND = 1 << 9;

    /** a move waiting for the slot change of the next tick (Netty thread only). */
    private boolean pending;
    /** That slot change arrived and selects the stick: the move is exempt if it stays. */
    private boolean excused;

    public NoSaddleCheck(PlayerData data) {
        super(data, "Movement", "nosaddle");
    }

    /** NETTY: the client sent the position of its vehicle. */
    public void onVehicleMove() {
        if (!isEnabled()) {
            pending = false;
            excused = false;
            return;
        }
        // the move that was waiting: did something select the stick before this one?
        settle(excused || heldByPackets());
        MovementContext context = data.getContext();
        long now = dev.prisma.ac.util.Clock.millis();
        if (context.vehicleControl != MovementContext.CONTROL_NO
                || now - context.vehicleMountedAt < 1000L
                || now - context.vehicleControlAt < 500L
                || data.recentlyTeleported()) {
            decreaseBuffer(0.5);
            return;
        }
        if (heldByPackets()) {
            // the slot change came first: the main thread has not sampled it yet
            decreaseBuffer(0.5);
            return;
        }
        if ((context.vehicleStickSlots & HOTBAR) != 0) {
            pending = true;
            excused = false;
            return;
        }
        fail();
    }

    /** NETTY: the client's slot change, after the tape has taken it. */
    public void onSlotChange(int slot) {
        if (!pending) {
            return;
        }
        if (!excused && holds(data.getContext().vehicleStickSlots, slot)) {
            excused = true;
            return;
        }
        // a slot without the stick, or a second change before the tick ended
        settle(false);
    }

    /** NETTY: the client's tick end (1.21.2+ clients). */
    public void onTickEnd() {
        if (pending && excused) {
            settle(true);
        }
    }

    private void settle(boolean exempt) {
        if (!pending) {
            return;
        }
        pending = false;
        excused = false;
        if (exempt) {
            decreaseBuffer(0.5);
        } else {
            fail();
        }
    }

    private boolean heldByPackets() {
        return holds(data.getContext().vehicleStickSlots, data.getTickTape().currentSlot());
    }

    /** Does the slot (0-8, -1 unknown) or the off hand hold the stick, in this mask? */
    static boolean holds(int sticks, int slot) {
        return (sticks & OFF_HAND) != 0 || (slot >= 0 && slot <= 8 && (sticks & (1 << slot)) != 0);
    }

    private void fail() {
        MovementContext context = data.getContext();
        increaseBuffer(1.0, setting("maxBuffer", 10.0),
                dev.prisma.ac.gui.Lang.t("guida ", "riding ") + context.vehicleTypeName.toLowerCase() + dev.prisma.ac.gui.Lang.t(" senza ", " without ") + context.vehicleMissing);
    }
}
