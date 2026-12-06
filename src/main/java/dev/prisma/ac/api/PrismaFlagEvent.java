package dev.prisma.ac.api;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.UUID;

/**
 * A PrismaAC check is about to flag a player. If it is cancelled, the flag
 * doesn't count: no VL, no alert, no cancelled hits, no
 * punishments, no line in the history.
 *
 * <h3>Mind the thread</h3>
 * Most checks run on the player's network thread: in that
 * case the event is ASYNCHRONOUS ({@link #isAsynchronous()} true) and the listener
 * must not touch the world, entities or inventories (only read its
 * own data and decide). World checks (placed blocks, hits) fire it
 * from the main thread.
 *
 * <pre>
 * &#64;EventHandler
 * public void onFlag(PrismaFlagEvent event) {
 *     if (event.getCategory().equalsIgnoreCase("movement") &amp;&amp; jumpPads.justUsed(event.getUniqueId())) {
 *         event.setCancelled(true);
 *     }
 * }
 * </pre>
 */
public final class PrismaFlagEvent extends Event implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final UUID uuid;
    private final String name;
    private final String check;
    private final String category;
    private final String info;
    private final double violationLevel;
    private final boolean punishable;
    private boolean cancelled;

    public PrismaFlagEvent(Player player, UUID uuid, String name, String check, String category, String info,
                           double violationLevel, boolean punishable) {
        super(!Bukkit.isPrimaryThread());
        this.player = player;
        this.uuid = uuid;
        this.name = name;
        this.check = check;
        this.category = category;
        this.info = info;
        this.violationLevel = violationLevel;
        this.punishable = punishable;
    }

    /** The player (can be null if they just left). */
    public Player getPlayer() {
        return player;
    }

    public UUID getUniqueId() {
        return uuid;
    }

    public String getPlayerName() {
        return name;
    }

    /** Name of the check, as in config.yml (e.g. "reach", "speed"). */
    public String getCheck() {
        return check;
    }

    /** Category of the check (Aim, Combat, Movement, World, Inventory, Packet...). */
    public String getCategory() {
        return category;
    }

    /** The detail of the flag, the same as in the alert. */
    public String getInfo() {
        return info;
    }

    /** The player's total VL BEFORE this flag. */
    public double getViolationLevel() {
        return violationLevel;
    }

    /** true if the check can lead to a punishment (punishable: 1). */
    public boolean isPunishable() {
        return punishable;
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancel) {
        this.cancelled = cancel;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }

    /** Is anyone listening? If not, the event isn't even created. */
    public static boolean hasListeners() {
        return HANDLERS.getRegisteredListeners().length > 0;
    }
}
