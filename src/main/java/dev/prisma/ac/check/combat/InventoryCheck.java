package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.data.TransactionTracker;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.util.Clock;

/**
 * CHECK - Inventory (inventory move, actions with a menu open, chest stealer).
 *
 * <h3>A - clicking while walking (client 1.21.2+)</h3>
 * When ANY screen opens, the client releases all keys and in the next
 * tick sends "no key pressed". v8: the judgment is in client ticks. Two
 * clicks at least {@code keyTicks} ticks apart, WITHOUT any change of the
 * keys in between and with the movement keys pressed, mean that the screen
 * was open and the keys were not released. A click made in the brief moment
 * between the opening and the release (less than a tick) is no longer
 * enough on its own.
 *
 * <h3>B - turning or attacking with a container open</h3>
 * With a screen open the mouse moves the cursor, not the view, and you
 * cannot hit. The server knows when it opened a container (and when the
 * client SAW it, with a transaction behind the opening): a rotation or
 * an attack after that moment and before the close is impossible.
 *
 * <h3>C - chest stealer (client 1.21.2+)</h3>
 * v8: we count the CONSECUTIVE client ticks that contain at least one
 * shift-click in the container. Several clicks in the same tick do not count
 * (shift + double click produces them in vanilla too). A stealer with a one-tick
 * delay makes a run as long as the chest; a hand does not keep up one click
 * per tick for half a second.
 *
 * <h3>D - inventory inside a portal (0.12, "PortalInventory")</h3>
 * With the player bounding box inside a Nether portal, the vanilla client
 * closes on its own every screen that is not the chat or the pause
 * menu (LocalPlayer.handleNetherPortalClient, every tick). A
 * "PortalInventory" module prevents this. A click in the inventory after
 * {@code portalMs} (800) of continuous stay in the portal cannot come
 * from an unmodified client. Client 1.21.2+ only.
 *
 * <h3>E - a window the server did not open (0.12, "ExtraInventory")</h3>
 * Every window with an id other than 0 (the player inventory) exists
 * because the server opened it (OPEN_WINDOW, or OPEN_HORSE_WINDOW). A
 * click on an id never opened, or already closed for more than two pings, is
 * the "extra" inventory of a modified client (a crafting table, a
 * chest, an anvil opened by the client). The vanilla server ignores them, but
 * the signature remains. We judge only after seeing at least one opening by the
 * server, or after two minutes of play (after a plugin reload we do not know
 * about a chest opened before it).
 *
 * <h3>F - MoreCarry (0.12.1, LiquidBounce "MoreCarry"/"XCarry")</h3>
 * The module blocks EVERY window close packet: the server believes
 * the inventory is still open and does not empty the 2x2 crafting grid
 * (InventoryMenu.removed empties it only on close): four extra slots.
 * With a chest, B already catches it (the server knows it opened it). For
 * the player inventory (id 0) there is no open packet, but a
 * click in window 0 says it was open, and the vanilla client ALWAYS sends
 * the close when closing. If after the clicks, without a close, the
 * player turns or hits (with a screen open the mouse moves the
 * cursor and you cannot hit), the grid is checked on the main thread: with
 * items inside it is MoreCarry. Empty grid: no advantage, not
 * judged (inventory-sorting mods that click with the inventory closed are
 * already caught by A). The state resets when the server opens or closes a
 * window, on respawn and on teleports (a world change removes the screen from
 * the client without a close). With {@code carryClose} (on by default) the
 * server closes the inventory like the vanilla close: the grid items
 * go back into the inventory and the advantage disappears.
 *
 * The buffer decreases over time and with clean clicks.
 */
public final class InventoryCheck extends Check {

    private volatile int containerId = -1;
    private volatile int openMarker;

    // E: windows opened by the server. id -> until when it is valid (OPEN = as long as it is open)
    private static final long OPEN = Long.MAX_VALUE;
    private final java.util.concurrent.ConcurrentHashMap<Integer, Long> windows =
            new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean openSeen;
    private final long createdAt = Clock.millis();

    // A
    private int inputSeq;
    private long anchorTick = Long.MIN_VALUE;
    private int anchorInputSeq;
    private float lastInputForward;
    private float lastInputSideways;
    private boolean lastInputJump;

    // C
    private long lastStealTick = Long.MIN_VALUE;
    private int stealStreak;

    private long lastDecayAt;

    // F (MoreCarry): the player inventory (id 0) clicked and never closed
    private volatile boolean inventoryUsed;
    private volatile long inventoryClickAt;
    private volatile long inventoryClickTick;
    private volatile long lastGridProbe;
    /** Bench only: how many items are in the 2x2 grid (instead of the main-thread check). */
    public static volatile java.util.function.ToIntFunction<PlayerData> testGrid;

    public InventoryCheck(PlayerData data) {
        super(data, "Inventory", "inventory");
    }

    // ---------------- open / close ----------------

    /** From the Netty thread (after sending): the server opened a container. */
    public void onServerOpen(int windowId, int marker) {
        this.inventoryUsed = false; // the new screen replaces the inventory (without a close from the client)
        this.containerId = windowId;
        this.openMarker = marker;
        this.stealStreak = 0;
        this.lastStealTick = Long.MIN_VALUE;
        this.openSeen = true;
        windows.put(windowId, OPEN);
    }

    /** From the Netty thread: the client confirmed it saw the opening. */
    public void onOpenAcked(long clientTick) {
        // the ack time is kept by the TransactionTracker (markerAckTime)
    }

    public int getOpenMarker() {
        return openMarker;
    }

    public void onServerClose() {
        this.inventoryUsed = false;
        int id = this.containerId;
        this.containerId = -1;
        if (id >= 0) {
            closeLater(id);
        }
    }

    /** 0.12: the server closes window {@code windowId} (clicks already sent still arrive). */
    public void onServerClose(int windowId) {
        this.inventoryUsed = false; // the client closes the screen on its own, without sending the close back
        if (this.containerId == windowId) {
            this.containerId = -1;
        }
        closeLater(windowId);
    }

    private void closeLater(int windowId) {
        long grace = 2L * Math.max(0, data.getTransactionPing()) + (long) setting("closeGraceMs", 400.0);
        windows.computeIfPresent(windowId, (k, v) -> Clock.millis() + grace);
    }

    public void onClientClose() {
        this.inventoryUsed = false;
        this.containerId = -1;
        this.anchorTick = Long.MIN_VALUE;
    }

    /**
     * 0.12: the client closes window {@code windowId}. Packets
     * arrive in order: after the close no click
     * with that id can be sent.
     */
    public void onClientClose(int windowId) {
        windows.remove(windowId);
        onClientClose();
    }

    /** true if the client certainly has the container open on screen. */
    private boolean containerVisible() {
        if (containerId < 0) {
            return false;
        }
        TransactionTracker tx = data.getTransactions();
        long ack = openMarker == 0 ? 0L : tx.markerAckTime(openMarker);
        return ack != 0L && Clock.millis() - ack > setting("openSettleMs", 150.0);
    }

    /** The buffer decreases over time: a few scattered events never add up. */
    private void decay() {
        long now = Clock.millis();
        if (lastDecayAt != 0L && now > lastDecayAt) {
            decreaseBuffer((now - lastDecayAt) / 1000.0 * setting("decayPerSecond", 0.05));
        }
        lastDecayAt = now;
    }

    // ---------------- A: clicking while walking ----------------

    /** From the Netty thread: every key-input packet (1.21.2+). */
    public void onInput(float forward, float sideways, boolean jump) {
        if (forward != lastInputForward || sideways != lastInputSideways || jump != lastInputJump) {
            inputSeq++;
            lastInputForward = forward;
            lastInputSideways = sideways;
            lastInputJump = jump;
        }
    }

    /** 0.12.1: the client asks to respawn: the death screen removed the inventory without a close. */
    public void onRespawn() {
        this.inventoryUsed = false;
    }

    /** From the Netty thread: a click in the window. */
    public void onClick(int windowId, String clickType, int slot) {
        if (windowId == 0) {
            // F: the player inventory is open now; the vanilla client will close it with a packet
            inventoryUsed = true;
            inventoryClickAt = Clock.millis();
            inventoryClickTick = data.getClientTick();
        }
        if (!isEnabled()) {
            return;
        }
        decay();
        MovementContext c = data.getContext();
        boolean flagged = false;

        // E: a window the server did not open.
        if (windowId != 0 && !data.isBedrockClient()
                && (openSeen || Clock.millis() - createdAt > (long) setting("learnMs", 120_000.0))) {
            Long until = windows.get(windowId);
            if (until == null || Clock.millis() > until) {
                flagged = true;
                increaseBuffer(1.0, setting("maxBuffer", 3.0), "E: click (" + clickType + dev.prisma.ac.gui.Lang.t(") nella finestra ", ") in window ")
                        + windowId + dev.prisma.ac.gui.Lang.t(" che il server non ha aperto", " that the server never opened"));
            }
        }

        // D: inventory inside a Nether portal (the client closes it on its own).
        long inPortal = c.portalSince;
        if (inPortal > 0L && data.isModernClient() && !data.isBedrockClient() && !data.recentlyTeleported()
                && Clock.millis() - inPortal >= (long) setting("portalMs", 800.0)) {
            flagged = true;
            increaseBuffer(1.0, setting("maxBuffer", 3.0), dev.prisma.ac.gui.Lang.t("D: click nell'inventario (", "D: inventory click (") + clickType + dev.prisma.ac.gui.Lang.t(") da ", ") after ")
                    + (Clock.millis() - inPortal) + dev.prisma.ac.gui.Lang.t(" ms dentro un portale del Nether (il client chiude le", " ms inside a Nether portal (the client closes")
                    + dev.prisma.ac.gui.Lang.t(" schermate da solo)", " screens on its own)"));
        }

        if (c.creative || data.isInVehicle() || !data.supportsTickEnd()) {
            anchorTick = Long.MIN_VALUE;
            return;
        }
        long tick = data.getClientTick();

        // A: movement keys held down between two distant clicks.
        boolean keys = c.inputKnown && (c.inputForward != 0f || c.inputSideways != 0f || c.inputJump);
        if (keys) {
            boolean sameKeys = anchorTick != Long.MIN_VALUE && anchorInputSeq == inputSeq;
            if (sameKeys && tick - anchorTick >= (long) setting("keyTicks", 3.0)
                    && data.isMovingHorizontally() && !data.recentlyTeleported()
                    && !data.recentlyPushed() && !data.isGliding() && !c.inWaterNowOrRecently()) {
                flagged = true;
                increaseBuffer(1.0, setting("maxBuffer", 3.0),
                        dev.prisma.ac.gui.Lang.t("A: click nell'inventario camminando (", "A: inventory click while walking (") + clickType + ", " + (tick - anchorTick) + " tick)");
            }
            if (!sameKeys) {
                anchorTick = tick;
                anchorInputSeq = inputSeq;
            }
        } else {
            anchorTick = Long.MIN_VALUE;
        }

        // C: chest stealer, only in containers opened by the server.
        if (windowId > 0 && windowId == containerId
                && clickType.equals("QUICK_MOVE")) {
            if (tick == lastStealTick) {
                // same tick: does not count, neither up nor down
            } else {
                stealStreak = tick == lastStealTick + 1 ? stealStreak + 1 : 1;
                lastStealTick = tick;
                int need = (int) setting("stealTicks", 10.0);
                if (stealStreak >= need) {
                    stealStreak = 0;
                    flagged = true;
                    increaseBuffer(1.0, setting("maxBuffer", 3.0),
                            "C: " + need + dev.prisma.ac.gui.Lang.t(" tick di fila con uno shift-click (stealer)", " ticks in a row with a shift-click (stealer)"));
                }
            }
        }
        if (!flagged) {
            decreaseBuffer(setting("reward", 0.05));
        }
    }

    // ---------------- B: turning / hitting with a menu open ----------------

    @Override
    public void onRotation(RotationUpdate update) {
        if (data.recentlyTeleported()) {
            inventoryUsed = false; // F: a teleport (or a world change) can remove the screen from the client
        }
        if (!isEnabled() || data.recentlyTeleported() || data.isInVehicle()) {
            return;
        }
        double moved = Math.abs(update.getDeltaYaw()) + Math.abs(update.getDeltaPitch());
        if (!containerVisible()) {
            if (moved > setting("minRotation", 1.0) && inventoryLeftOpen()) {
                suspectCarry(dev.prisma.ac.gui.Lang.t("si gira (", "turns (") + MathUtil.round(moved, 2) + dev.prisma.ac.gui.Lang.t(" gradi)", " degrees)"));
            }
            return;
        }
        decay();
        if (moved > setting("minRotation", 1.0)) {
            increaseBuffer(1.0, setting("maxBuffer", 3.0),
                    dev.prisma.ac.gui.Lang.t("B: si gira con un contenitore aperto (", "B: turns with a container open (") + MathUtil.round(moved, 2) + dev.prisma.ac.gui.Lang.t(" gradi)", " degrees)"));
        }
    }

    @Override
    public void onAttack() {
        if (!isEnabled()) {
            return;
        }
        if (!containerVisible()) {
            if (inventoryLeftOpen()) {
                suspectCarry("colpisce");
            }
            return;
        }
        decay();
        increaseBuffer(1.5, setting("maxBuffer", 3.0), dev.prisma.ac.gui.Lang.t("B: attacca con un contenitore aperto", "B: attacks with a container open"));
    }

    // ---------------- F: MoreCarry ----------------

    /** F: the player inventory was clicked and the client never closed it (at least one tick later). */
    private boolean inventoryLeftOpen() {
        if (!inventoryUsed || data.getContext().creative || data.isBedrockClient() || data.isInVehicle()) {
            return false;
        }
        if (Clock.millis() - inventoryClickAt < (long) setting("carryMs", 250.0)) {
            return false;
        }
        return !data.supportsTickEnd() || data.getClientTick() > inventoryClickTick;
    }

    /** F: the 2x2 grid is checked on the main thread (at most once per second). */
    private void suspectCarry(String what) {
        long now = Clock.millis();
        if (now - lastGridProbe < 1000L) {
            return;
        }
        lastGridProbe = now;
        java.util.function.ToIntFunction<PlayerData> probe = testGrid;
        if (probe != null) {
            judgeCarry(probe.applyAsInt(data), what, null);
            return;
        }
        dev.prisma.ac.platform.Platform plugin = dev.prisma.ac.platform.Platform.get();
        if (plugin == null || !plugin.isRunning()) {
            return;
        }
        plugin.runSync(() -> {
            dev.prisma.ac.platform.PlayerHandle player = plugin.player(data.getUuid());
            if (player != null && player.isOnline()) {
                judgeCarry(player.craftingGridItems(), what, player);
            }
        });
    }

    private void judgeCarry(int items, String what, dev.prisma.ac.platform.PlayerHandle player) {
        if (items <= 0 || !inventoryUsed) {
            return; // empty grid (no advantage) or closed in the meantime
        }
        // weight 2: with carryClose the first case already returns the grid to the inventory; on the second use, the alert
        increaseBuffer(setting("carryWeight", 2.0), setting("maxBuffer", 3.0), "F: " + what + dev.prisma.ac.gui.Lang.t(" con ", " with ") + items
                + dev.prisma.ac.gui.Lang.t(" oggetti nella griglia 2x2 e l'inventario mai chiuso (MoreCarry)", " items in the 2x2 grid and the inventory never closed (MoreCarry)"));
        if (player != null && setting("carryClose", 1.0) >= 0.5) {
            // like the vanilla close: InventoryMenu.removed puts the grid back into the inventory
            player.closeInventory();
            inventoryUsed = false;
        }
    }
}
