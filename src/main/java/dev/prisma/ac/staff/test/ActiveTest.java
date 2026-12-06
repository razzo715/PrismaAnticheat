package dev.prisma.ac.staff.test;

import dev.prisma.ac.PrismaPlugin;
import org.bukkit.entity.Player;

import java.util.UUID;

/**
 * An active test: the anticheat does something to the player (moves their
 * totem, pushes them) and watches how the client reacts.
 *
 * Staff start it with /prisma test, or it starts on its own if its
 * automatic mode is on. The result goes to whoever started it; if it
 * started on its own, to all staff with alerts on.
 */
abstract class ActiveTest {

    protected final PrismaPlugin plugin;
    protected final Player target;
    /** Who started it, null if automatic or from the console. */
    protected final UUID staff;
    protected final boolean automatic;
    protected final long startedAt;
    /** The player was hit during the test: the result is worth less. */
    protected boolean disturbed;

    ActiveTest(PrismaPlugin plugin, Player target, UUID staff, boolean automatic) {
        this.plugin = plugin;
        this.target = target;
        this.staff = staff;
        this.automatic = automatic;
        this.startedAt = System.currentTimeMillis();
    }

    abstract String name();

    /** One server tick. @return true when the test is finished. */
    abstract boolean tick(long now);

    /** Interrupted (quit, shutdown): put back whatever was touched. */
    abstract void abort(String why);

    /** A lethal hit is about to arrive. @return true if the test has put things back. */
    boolean onLethalDamage() {
        return false;
    }

    /** To whoever started it; if automatic or from the console, to all staff with alerts. */
    protected void report(String message) {
        plugin.getStaff().getAlerts().report(staff, automatic || staff == null, message);
    }
}
