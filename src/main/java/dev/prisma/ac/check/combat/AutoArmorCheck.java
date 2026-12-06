package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.util.Clock;

/**
 * CHECK - AutoArmor (armor equipped without opening the inventory).
 *
 * <h3>What the server sees</h3>
 * Equipping a piece from the inventory is a click in window 0 that puts
 * something into slots 5-8 (helmet, chestplate, leggings, boots): the client
 * declares it in the changed slots of the packet. An autoarmor does the same
 * click, but without opening the inventory: while running, while turning the
 * view, inside the tick. The player's inventory opens without packets, so
 * the server does not see it open: it infers it from what happens around the
 * click. With a screen open the vanilla client does NOT turn the view (the
 * mouse moves the cursor) and releases all movement keys.
 *
 * <h3>A - the view turns before and after the click</h3>
 * A real rotation in the tick before the click and again in the tick of the
 * click. A human would have to, in 50 ms: see the inventory open, click the
 * piece, close it and move the mouse again. It can't be done.
 *
 * <h3>B - movement keys held down</h3>
 * Like A of the inventory check: when the screen opens the client sends "no
 * keys" BEFORE any click. A piece equipped with keys held down for at least
 * {@code keyTicks} ticks, while actually walking, does not go through a
 * screen.
 *
 * <h3>P - click after the movement, in the same tick</h3>
 * The client sends screen clicks between one tick and the next, never between
 * the movement packet and the tick end: only code that runs INSIDE the tick
 * gets there. Deterministic (except for teleports, to which the client
 * responds immediately with a position).
 *
 * <h3>What it does NOT look at: speed</h3>
 * A human with Mouse Tweaks can also put on four pieces in an instant
 * (shift + drag over the items): speed alone would accuse honest
 * players.
 *
 * Only 1.21.2+ clients (the tick end is needed), no Bedrock, creative,
 * vehicles. Warning: mods that swap elytra and chestplate with a key
 * without opening the inventory do exactly what an autoarmor does, and
 * get flagged.
 */
public final class AutoArmorCheck extends Check {

    private boolean tickEndKnown;
    private boolean movedThisTick;
    private long lastRotationTick = Long.MIN_VALUE;

    /** A: click with the view turning in the previous tick; expects a rotation in this tick. */
    private long armedTick = Long.MIN_VALUE;
    private int armedClicks;
    private String armedPiece = "";

    // B: keys
    private long inputTick = Long.MIN_VALUE;
    private float lastForward;
    private float lastSideways;
    private boolean lastJump;

    private long lastDecayAt;

    public AutoArmorCheck(PlayerData data) {
        super(data, "Inventory", "autoarmor");
    }

    /** From the Netty thread: every key packet (1.21.2+, arrives only when they change). */
    public void onInput(float forward, float sideways, boolean jump) {
        if (inputTick == Long.MIN_VALUE || forward != lastForward || sideways != lastSideways || jump != lastJump) {
            inputTick = data.getClientTick();
            lastForward = forward;
            lastSideways = sideways;
            lastJump = jump;
        }
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        if (signal.getType() == PacketSignal.Type.MOVE) {
            movedThisTick = true;
        } else if (signal.getType() == PacketSignal.Type.TICK_END) {
            tickEndKnown = true;
            movedThisTick = false;
            if (armedTick != Long.MIN_VALUE && data.getClientTick() > armedTick) {
                armedTick = Long.MIN_VALUE; // no rotation in the tick of the click: it could have been a screen
                armedClicks = 0;
            }
        }
    }

    @Override
    public void onRotation(RotationUpdate update) {
        long tick = data.getClientTick();
        if (armedTick == tick && armedClicks > 0 && judgeable()) {
            decay();
            increaseBuffer(setting("weightA", 1.0) * armedClicks, setting("maxBuffer", 2.0),
                    "A: " + armedPiece + dev.prisma.ac.gui.Lang.t(" indossato con la visuale che gira nel tick prima e in quello del click", " equipped while the view was turning in the tick before and in the click tick"));
        }
        armedTick = Long.MIN_VALUE;
        armedClicks = 0;
        lastRotationTick = tick;
    }

    /**
     * From the Netty thread: a click in a window. {@code armorSlot} = the
     * armor slot (5-8) that the click fills according to the client, -1 if the
     * click does not equip anything.
     */
    public void onWindowClick(int windowId, int armorSlot) {
        if (windowId != 0 || armorSlot < 5 || armorSlot > 8 || !judgeable()) {
            return;
        }
        decay();
        long tick = data.getClientTick();
        String piece = piece(armorSlot);
        double max = setting("maxBuffer", 2.0);

        if (movedThisTick) {
            increaseBuffer(setting("weightP", 1.5), max,
                    "P: " + piece + dev.prisma.ac.gui.Lang.t(" indossato dopo il movimento, dentro il tick", " equipped after the movement, within the tick"));
            return;
        }

        MovementContext c = data.getContext();
        boolean keys = c.inputKnown && (c.inputForward != 0f || c.inputSideways != 0f || c.inputJump);
        long held = inputTick == Long.MIN_VALUE ? -1L : tick - inputTick;
        if (keys && held >= (long) setting("keyTicks", 2.0) && data.isMovingHorizontally()
                && !data.recentlyPushed() && !data.isGliding() && !c.inWaterNowOrRecently()) {
            increaseBuffer(setting("weightB", 1.0), max,
                    "B: " + piece + dev.prisma.ac.gui.Lang.t(" indossato camminando (tasti premuti da ", " equipped while walking (keys held for ") + held + " tick)");
            return;
        }

        if (lastRotationTick == tick - 1) {
            if (armedTick != tick) {
                armedClicks = 0;
            }
            armedTick = tick;
            armedClicks++;
            armedPiece = piece;
            return;
        }
        decreaseBuffer(setting("reward", 0.25));
    }

    private boolean judgeable() {
        MovementContext c = data.getContext();
        return isEnabled() && tickEndKnown && data.supportsTickEnd() && data.isModernClient()
                && !data.recentlyTeleported() && !data.isInVehicle() && !c.creative
                // Bedrock (Geyser/Floodgate): the inventory arrives translated, with its own timing
                && data.getUuid().getMostSignificantBits() != 0L;
    }

    /** The buffer decays over time: a few scattered episodes never add up. */
    private void decay() {
        long now = Clock.millis();
        if (lastDecayAt != 0L && now > lastDecayAt) {
            decreaseBuffer((now - lastDecayAt) / 1000.0 * setting("decayPerSecond", 0.02));
        }
        lastDecayAt = now;
    }

    private static String piece(int slot) {
        switch (slot) {
            case 5: return dev.prisma.ac.gui.Lang.t("elmo", "helmet");
            case 6: return dev.prisma.ac.gui.Lang.t("pettorale", "chestplate");
            case 7: return dev.prisma.ac.gui.Lang.t("gambali", "leggings");
            default: return dev.prisma.ac.gui.Lang.t("stivali", "boots");
        }
    }
}
