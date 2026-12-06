package dev.prisma.ac.esp;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

/**
 * 0.12.1: the anti-ESP at the moment the server is about to send an entity to a player (Paper). It lives in a
 * separate class and is registered only if the event exists (like PaperElytraListener): Bukkit, when registering a
 * listener, reads the types of all its methods, and on Spigot a Paper class among those types would prevent startup.
 */
public final class PaperTrackListener implements Listener {

    private final VisibilityService visibility;

    public PaperTrackListener(VisibilityService visibility) {
        this.visibility = visibility;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onTrack(io.papermc.paper.event.player.PlayerTrackEntityEvent event) {
        if (visibility.blockTrackStart(event.getPlayer(), event.getEntity())) {
            event.setCancelled(true);
        }
    }
}
