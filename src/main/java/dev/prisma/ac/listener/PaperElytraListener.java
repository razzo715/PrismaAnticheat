package dev.prisma.ac.listener;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

/**
 * v8.1: the only piece that uses a Paper event. It lives in a separate class
 * and is registered only if the event exists: Bukkit, when registering a listener,
 * reads the types of all its methods, and on Spigot a Paper class among
 * those types prevented the plugin from starting.
 */
public final class PaperElytraListener implements Listener {

    private final PhysicsListener physics;

    public PaperElytraListener(PhysicsListener physics) {
        this.physics = physics;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onElytraBoost(com.destroystokyo.paper.event.player.PlayerElytraBoostEvent event) {
        int ticks = 40;
        try {
            if (event.getFirework() != null) {
                ticks = Math.max(ticks, event.getFirework().getTicksToDetonate() + 5);
            }
        } catch (Throwable missingApi) {
            // unknown duration: the maximum of a flight duration 3 rocket is used
            ticks = 60;
        }
        physics.markFirework(event.getPlayer(), ticks);
    }
}
