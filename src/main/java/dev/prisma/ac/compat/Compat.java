package dev.prisma.ac.compat;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

/**
 * v8.1: Spigot and Paper compatibility.
 *
 * The plugin runs on both. In here live the few things that Paper
 * offers and Spigot does not, each with its alternative built only with the
 * Bukkit API. No Paper class is named in this file: the JVM would already look
 * for it when loading the class, and on Spigot the plugin would not
 * start (that is the {@code NoClassDefFoundError: DataComponentType} error
 * of 0.8.0).
 *
 * Methods missing on Spigot are tried once: at the first
 * {@code NoSuchMethodError} we switch to the alternative for good, without
 * creating an exception on every tick.
 */
public final class Compat {

    private Compat() {
    }

    /** true if the server has Paper's event for rockets with elytra. */
    public static final boolean PAPER_ELYTRA_EVENT =
            classExists("com.destroystokyo.paper.event.player.PlayerElytraBoostEvent");

    /** 0.12.1: Paper notifies when it is about to send an entity to a player (anti-ESP on arrival). */
    public static final boolean PAPER_TRACK_EVENT =
            classExists("io.papermc.paper.event.player.PlayerTrackEntityEvent");

    private static volatile boolean paperCollisions = true;
    private static volatile boolean interactionPointApi = true;
    private static volatile boolean clickedPositionApi = true;
    private static volatile boolean gliderMetaApi = true;

    public static boolean classExists(String name) {
        try {
            Class.forName(name, false, Compat.class.getClassLoader());
            return true;
        } catch (Throwable missing) {
            return false;
        }
    }

    /** Server name for the startup log. */
    public static String platform() {
        return PAPER_ELYTRA_EVENT || classExists("io.papermc.paper.datacomponent.DataComponentTypes")
                ? "Paper" : "Spigot/Bukkit";
    }

    // =====================================================================
    //  collisions
    // =====================================================================

    /**
     * Anything solid (blocks or entities you can stand on) inside the
     * bounding box? On Paper it is {@code World#hasCollisionsIn}; on Spigot we read
     * the collision shapes of the blocks and the nearby solid entities.
     * Main thread only; the caller guarantees the chunks are loaded.
     */
    public static boolean hasCollisions(World world, BoundingBox box) {
        if (paperCollisions) {
            try {
                return world.hasCollisionsIn(box);
            } catch (LinkageError spigot) {
                paperCollisions = false;
            }
        }
        return blockCollisions(world, box) || entityCollisions(world, box);
    }

    /** Only the blocks, with their real collision shapes. */
    public static boolean blockCollisions(World world, BoundingBox box) {
        int x0 = floor(box.getMinX());
        int x1 = floor(box.getMaxX());
        int z0 = floor(box.getMinZ());
        int z1 = floor(box.getMaxZ());
        // one extra level below: fences and walls are 1.5 tall
        int y0 = floor(box.getMinY()) - 1;
        int y1 = floor(box.getMaxY());
        for (int bx = x0; bx <= x1; bx++) {
            for (int bz = z0; bz <= z1; bz++) {
                for (int by = y0; by <= y1; by++) {
                    // air has an empty shape: no type check
                    Block block = world.getBlockAt(bx, by, bz);
                    for (BoundingBox part : block.getCollisionShape().getBoundingBoxes()) {
                        // collision shapes are relative to the block
                        if (part.getMinX() + bx < box.getMaxX() && part.getMaxX() + bx > box.getMinX()
                                && part.getMinY() + by < box.getMaxY() && part.getMaxY() + by > box.getMinY()
                                && part.getMinZ() + bz < box.getMaxZ() && part.getMaxZ() + bz > box.getMinZ()) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /** Entities that vanilla makes you bump into or stand on. */
    public static boolean entityCollisions(World world, BoundingBox box) {
        return !world.getNearbyEntities(box, Compat::solidEntity).isEmpty();
    }

    private static boolean solidEntity(Entity entity) {
        String name = entity.getType().name();
        return name.contains("BOAT") || name.contains("RAFT") || name.contains("MINECART")
                || name.equals("SHULKER") || name.equals("HAPPY_GHAST");
    }

    // =====================================================================
    //  clicked point
    // =====================================================================

    /**
     * The exact point clicked by the client, in world coordinates, or null.
     * Paper: {@code getInteractionPoint}; Spigot: {@code getClickedPosition}
     * (relative to the block).
     */
    public static Location interactionPoint(PlayerInteractEvent event) {
        if (interactionPointApi) {
            try {
                return event.getInteractionPoint();
            } catch (LinkageError missing) {
                interactionPointApi = false;
            }
        }
        if (clickedPositionApi) {
            try {
                Vector relative = event.getClickedPosition();
                Block block = event.getClickedBlock();
                if (relative == null || block == null) {
                    return null;
                }
                return block.getLocation().add(relative);
            } catch (LinkageError missing) {
                clickedPositionApi = false;
            }
        }
        return null;
    }

    private static volatile boolean criticalApi = true;

    /**
     * Is the hit a critical according to the server? With {@code isCritical} if
     * available; otherwise with the same conditions as vanilla, read from the
     * server state at the moment of the hit (falling, not on the ground, not on
     * ladders, not in water, without Blindness, not in a vehicle, not sprinting,
     * target alive). The strength of the hit cannot be read (the server has
     * already reset it): it counts as full, and that is enough for the criticals
     * check, because it looks at whether the jump was real, not at how strong
     * the hit was.
     */
    public static Boolean critical(org.bukkit.event.entity.EntityDamageByEntityEvent event) {
        if (criticalApi) {
            try {
                return event.isCritical();
            } catch (LinkageError missing) {
                criticalApi = false;
            }
        }
        try {
            if (!(event.getDamager() instanceof org.bukkit.entity.Player player)
                    || !(event.getEntity() instanceof org.bukkit.entity.LivingEntity)
                    || event.getCause() != org.bukkit.event.entity.EntityDamageEvent.DamageCause.ENTITY_ATTACK) {
                return false;
            }
            @SuppressWarnings("deprecation")
            boolean onGround = player.isOnGround();
            return player.getFallDistance() > 0.0f && !onGround && !player.isClimbing() && !player.isInWater()
                    && !player.hasPotionEffect(org.bukkit.potion.PotionEffectType.BLINDNESS)
                    && !player.isInsideVehicle() && !player.isSprinting();
        } catch (Throwable unknown) {
            return null;
        }
    }

    // =====================================================================
    //  elytra
    // =====================================================================

    /**
     * Does the item allow gliding? Elytra, or (1.21.2+) any item with
     * the "glider" component added by hand. It uses Bukkit's {@code ItemMeta#isGlider},
     * which exists on both Spigot and Paper.
     */
    public static boolean canGlide(ItemStack item) {
        if (item == null) {
            return false;
        }
        Material type = item.getType();
        if (type.isAir()) {
            return false;
        }
        if (type.name().equals("ELYTRA")) {
            return true;
        }
        if (gliderMetaApi && item.hasItemMeta()) {
            try {
                ItemMeta meta = item.getItemMeta();
                return meta != null && meta.isGlider();
            } catch (LinkageError old) {
                gliderMetaApi = false;
            }
        }
        return false;
    }

    private static int floor(double v) {
        return (int) Math.floor(v);
    }
}
