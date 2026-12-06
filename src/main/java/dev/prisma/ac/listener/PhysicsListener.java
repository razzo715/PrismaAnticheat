package dev.prisma.ac.listener;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.data.DataManager;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.util.Clock;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPistonEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.util.List;

/**
 * World events that move the player without them deciding it, MAIN
 * THREAD. Each one opens a window in which the prediction engine stays silent.
 *
 * <ul>
 *   <li><b>pistons</b>: they push and pull players (and with slime they
 *       launch them). The client simulates the piston on its own, so the movement
 *       arrives in the packets as if the player had decided it. Before, it was a sure
 *       false positive for fly, step and simulation near any piston
 *       machine;</li>
 *   <li><b>elytra rockets</b>: using the rocket while gliding (and on Paper
 *       also the dedicated event) tells when the boost starts and how long it lasts,
 *       and the elytra check adds it to the candidates;</li>
 *   <li><b>Levitation and Slow Falling</b>: the server sends the change to
 *       the client right after this event, while the per-tick sample comes at the start
 *       of the next tick. The new state is recorded here, so a client with a low ping
 *       never has its first movement under the new effect judged under the old one.</li>
 * </ul>
 */
public final class PhysicsListener implements Listener {

    private final DataManager dataManager;

    public PhysicsListener(DataManager dataManager) {
        this.dataManager = dataManager;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        markNearPiston(event, event.getBlocks());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        markNearPiston(event, event.getBlocks());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPotionEffect(EntityPotionEffectEvent event) {
        PotionEffectType type = event.getModifiedType();
        boolean levitationType = PotionEffectType.LEVITATION.equals(type);
        if (!(event.getEntity() instanceof Player) || !levitationType && !PotionEffectType.SLOW_FALLING.equals(type)) {
            return;
        }
        PotionEffect after = event.getNewEffect();
        PotionEffect before = event.getOldEffect();
        if (after != null && before != null && !event.isOverride()) {
            return; // the server keeps the effect it has
        }
        PlayerData data = dataManager.get(event.getEntity().getUniqueId());
        if (data == null) {
            return;
        }
        MovementContext c = data.getContext();
        MovementContext.VerticalEffects now = c.verticalEffects;
        int levitation = now.levitation;
        boolean slowFalling = now.slowFalling;
        if (levitationType) {
            // An existing effect only ever gains amplifier (a weaker one waits hidden under it)
            levitation = after == null ? -1 : Math.max(Math.max(0, Math.min(255, after.getAmplifier())),
                    before == null ? -1 : Math.max(0, Math.min(255, before.getAmplifier())));
        } else {
            slowFalling = after != null;
        }
        c.sampleVerticalEffects(levitation, slowFalling, Clock.millis());
    }

    private void markNearPiston(BlockPistonEvent event, List<Block> moved) {
        Block piston = event.getBlock();
        World world = piston.getWorld();
        // The pushed block can end up as far as 12 blocks from the piston: we
        // take the center between the piston and the last moved block, and a wide radius.
        double cx = piston.getX() + 0.5;
        double cy = piston.getY() + 0.5;
        double cz = piston.getZ() + 0.5;
        double radius = 3.5;
        if (!moved.isEmpty()) {
            Block last = moved.get(moved.size() - 1);
            cx = (cx + last.getX() + 0.5) / 2.0;
            cy = (cy + last.getY() + 0.5) / 2.0;
            cz = (cz + last.getZ() + 0.5) / 2.0;
            radius += moved.size() / 2.0 + 1.0;
        }
        long now = Clock.millis();
        for (Entity entity : world.getNearbyEntities(new Location(world, cx, cy, cz), radius, radius, radius)) {
            if (entity instanceof Player) {
                PlayerData data = dataManager.get(entity.getUniqueId());
                if (data != null) {
                    data.getContext().lastPistonAt = now;
                }
            }
        }
    }

    /**
     * v8.1: elytra rocket, with the Bukkit API only (Spigot doesn't have
     * Paper's event). The server launches the rocket when it receives the item
     * use from a gliding player: the maximum flight duration is
     * {@code 10 * (1 + potenza) + 11} ticks. On Paper
     * {@link PaperElytraListener} also arrives, more precise: the longer window wins.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onFireworkUse(org.bukkit.event.player.PlayerInteractEvent event) {
        org.bukkit.event.block.Action action = event.getAction();
        if (action != org.bukkit.event.block.Action.RIGHT_CLICK_AIR
                && action != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        if (event.useItemInHand() == org.bukkit.event.Event.Result.DENY) {
            return;
        }
        org.bukkit.inventory.ItemStack item = event.getItem();
        Player player = event.getPlayer();
        if (item == null || !item.getType().name().equals("FIREWORK_ROCKET") || !player.isGliding()) {
            return;
        }
        int power = 1;
        try {
            if (item.getItemMeta() instanceof org.bukkit.inventory.meta.FireworkMeta meta) {
                power = meta.getPower();
            }
        } catch (Throwable ignored) {
            // unreadable meta: duration of a normal rocket
        }
        markFirework(player, 10 * (1 + Math.max(0, power)) + 11 + 5);
    }

    /**
     * a Riptide launch the server saw, with its push. The exact engine models a level only after one
     * launch gave the vanilla push (a datapack may change it, see {@link dev.prisma.ac.physics.RiptideForce}). A
     * cancelled launch counts too: the server computes the push before the event.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onRiptide(org.bukkit.event.player.PlayerRiptideEvent event) {
        try {
            dev.prisma.ac.physics.RiptideForce.learn(
                    event.getItem().getEnchantmentLevel(org.bukkit.enchantments.Enchantment.RIPTIDE),
                    event.getVelocity().length());
        } catch (Throwable older) {
            // a server whose event has no push: every level stays unknown, out of model
        }
    }

    /** Opens the rocket window for {@code ticks} ticks (plus one ping). */
    void markFirework(Player player, int ticks) {
        PlayerData data = dataManager.get(player.getUniqueId());
        if (data == null) {
            return;
        }
        // The client starts the boost half a ping later, when it receives the rocket.
        long window = ticks * 50L + Math.max(0, data.getTransactionPing()) + 300L;
        data.getContext().fireworkUntil = Math.max(data.getContext().fireworkUntil, Clock.millis() + window);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        PrismaPlugin plugin = PrismaPlugin.getInstance();
        if (plugin != null) {
            plugin.getSampler().forget(event.getPlayer().getUniqueId());
        }
    }
}
