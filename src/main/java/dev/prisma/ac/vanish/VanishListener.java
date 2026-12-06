package dev.prisma.ac.vanish;

import dev.prisma.ac.PrismaPlugin;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.ServerListPingEvent;

import java.util.Iterator;

/** The vanish Bukkit events: joins, quits and the small leaks. */
public final class VanishListener implements Listener {

    private final PrismaPlugin plugin;
    private final VanishService vanish;

    public VanishListener(PrismaPlugin plugin, VanishService vanish) {
        this.plugin = plugin;
        this.vanish = vanish;
    }

    /** As early as possible: before the server sends the tab list to the others. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoinEarly(PlayerJoinEvent event) {
        vanish.onJoin(event.getPlayer());
    }

    /** As late as possible: other plugins change the join message. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onJoinLate(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (vanish.isVanished(player)) {
            event.setJoinMessage(null);
            player.sendMessage(ChatColor.translateAlternateColorCodes('&',
                    dev.prisma.ac.gui.Lang.t("&8[&bVanish&8] &7Sei entrato &bin vanish&7: nessuno ti vede. &8/", "&8[&bVanish&8] &7You are now &bin vanish&7: nobody can see you. &8/")
                            + dev.prisma.ac.staff.StaffCommandLabels.label("pvanish") + dev.prisma.ac.gui.Lang.t(" per uscire", " to leave")));
        }
        Bukkit.getScheduler().runTaskLater(plugin, () -> vanish.afterJoin(player), 2L);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onQuitMessage(PlayerQuitEvent event) {
        if (vanish.isVanished(event.getPlayer())) {
            event.setQuitMessage(null);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        vanish.onQuit(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(PlayerDeathEvent event) {
        if (vanish.isVanished(event.getEntity())) {
            event.setDeathMessage(null);
        }
    }

    /** Invulnerable, except void and /kill: nobody must stay stuck. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (!vanish.isInvulnerable() || !(event.getEntity() instanceof Player)
                || !vanish.isVanished((Player) event.getEntity())) {
            return;
        }
        String cause = event.getCause().name();
        if (cause.equals("VOID") || cause.equals("SUICIDE") || cause.equals("KILL")) {
            return;
        }
        event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onTarget(EntityTargetLivingEntityEvent event) {
        if (vanish.isNoMobTarget() && event.getTarget() instanceof Player
                && vanish.isVanished((Player) event.getTarget())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        Entity entity = event.getEntity();
        if (vanish.isNoPickup() && entity instanceof Player && vanish.isVanished((Player) entity)) {
            event.setCancelled(true);
        }
    }

    /** Pressure plates, tripwires, farmland, turtle eggs. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onPhysical(PlayerInteractEvent event) {
        if (event.getAction() == Action.PHYSICAL && vanish.isNoPhysical()
                && vanish.isVanished(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    /** Sculk sensors and shriekers (which can summon a warden). */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSculk(org.bukkit.event.block.BlockReceiveGameEvent event) {
        if (event.getEntity() instanceof Player && vanish.isVanished((Player) event.getEntity())) {
            event.setCancelled(true);
        }
    }

    /** Player list and count in the server ping. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onPing(ServerListPingEvent event) {
        if (!vanish.isHideFromServerList()) {
            return;
        }
        try {
            Iterator<Player> it = event.iterator();
            while (it.hasNext()) {
                if (vanish.isVanished(it.next())) {
                    it.remove();
                }
            }
        } catch (UnsupportedOperationException notSupported) {
            // implementation that does not allow removing names: too bad
        }
    }
}
