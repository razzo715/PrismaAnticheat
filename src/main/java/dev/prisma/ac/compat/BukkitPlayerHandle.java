package dev.prisma.ac.compat;

import dev.prisma.ac.platform.PlayerHandle;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.CraftingInventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.util.Vector;

/** {@link PlayerHandle} over a Bukkit player (main thread). */
public final class BukkitPlayerHandle implements PlayerHandle {

    private static final String TOTEM = "TOTEM_OF_UNDYING";

    private final Player player;

    public BukkitPlayerHandle(Player player) {
        this.player = player;
    }

    public Player player() {
        return player;
    }

    /** The name of the item in use (lowercase), "?" if it cannot be read. */
    public static String itemInUse(Player player) {
        try {
            ItemStack item = player.getItemInUse();
            return item == null ? "?" : item.getType().name().toLowerCase(java.util.Locale.ROOT);
        } catch (Throwable oldApi) {
            return "?";
        }
    }

    private static boolean isTotem(ItemStack item) {
        return item != null && item.getType() != null && item.getType().name().equals(TOTEM);
    }

    private static boolean isEmpty(ItemStack item) {
        return item == null || item.getType() == null || item.getType().name().endsWith("AIR");
    }

    @Override
    public boolean isOnline() {
        return player.isOnline();
    }

    @Override
    public boolean isDead() {
        return player.isDead();
    }

    @Override
    public boolean hasBypass() {
        return player.hasPermission("prisma.bypass");
    }

    @Override
    public boolean isCreativeOrSpectator() {
        GameMode mode = player.getGameMode();
        return mode == GameMode.CREATIVE || mode == GameMode.SPECTATOR;
    }

    @Override
    public boolean isFlying() {
        return player.isFlying();
    }

    @Override
    public boolean isGliding() {
        return player.isGliding();
    }

    @Override
    public boolean isInsideVehicle() {
        return player.isInsideVehicle();
    }

    @Override
    public boolean canFly() {
        return player.getAllowFlight();
    }

    @Override
    public int ping() {
        return player.getPing();
    }

    @Override
    public double[] location() {
        Location l = player.getLocation();
        return new double[]{l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch()};
    }

    @Override
    public float width() {
        return (float) player.getWidth();
    }

    @Override
    public float height() {
        return (float) player.getHeight();
    }

    @Override
    public boolean teleport(double x, double y, double z, float yaw, float pitch) {
        World world = player.getWorld();
        return player.teleport(new Location(world, x, y, z, yaw, pitch), PlayerTeleportEvent.TeleportCause.PLUGIN);
    }

    @Override
    public boolean insideBorder(double x, double z) {
        World world = player.getWorld();
        return world.getWorldBorder().isInside(new Location(world, x, player.getLocation().getY(), z));
    }

    @Override
    public void setVelocity(double x, double y, double z) {
        player.setVelocity(new Vector(x, y, z));
    }

    @Override
    public void leaveVehicle() {
        player.leaveVehicle();
    }

    @Override
    public void closeInventory() {
        player.closeInventory();
    }

    @Override
    public float fallDistance() {
        return player.getFallDistance();
    }

    @Override
    public void setFallDistance(float blocks) {
        player.setFallDistance(blocks);
    }

    @Override
    public boolean offhandTotem() {
        return isTotem(player.getInventory().getItemInOffHand());
    }

    @Override
    public int stashOffhandTotem() {
        PlayerInventory inventory = player.getInventory();
        ItemStack totem = inventory.getItemInOffHand();
        if (!isTotem(totem)) {
            return -1;
        }
        int free = -1;
        for (int slot = 9; slot <= 35; slot++) {
            if (isEmpty(inventory.getItem(slot))) {
                free = slot;
                break;
            }
        }
        if (free < 0) {
            return -1;
        }
        inventory.setItem(free, totem.clone());
        inventory.setItemInOffHand(null);
        player.updateInventory();
        return free;
    }

    @Override
    public void consumeTotem(int slot) {
        PlayerInventory inventory = player.getInventory();
        ItemStack stashed = inventory.getItem(slot);
        if (stashed != null && isTotem(stashed)) {
            if (stashed.getAmount() > 1) {
                stashed.setAmount(stashed.getAmount() - 1);
                inventory.setItem(slot, stashed);
            } else {
                inventory.setItem(slot, null);
            }
        }
    }

    @Override
    public void restoreTotem(int slot) {
        PlayerInventory inventory = player.getInventory();
        ItemStack stashed = inventory.getItem(slot);
        if (isEmpty(inventory.getItemInOffHand()) && stashed != null && isTotem(stashed)) {
            inventory.setItemInOffHand(stashed.clone());
            inventory.setItem(slot, null);
            player.updateInventory();
        }
    }

    @Override
    public int craftingGridItems() {
        InventoryView view = player.getOpenInventory();
        if (view.getType() != InventoryType.CRAFTING || !(view.getTopInventory() instanceof CraftingInventory)) {
            return 0;
        }
        int items = 0;
        for (ItemStack item : ((CraftingInventory) view.getTopInventory()).getMatrix()) {
            if (item != null && item.getType() != Material.AIR) {
                items += item.getAmount();
            }
        }
        return items;
    }

    @Override
    public String itemInUse() {
        return itemInUse(player);
    }
}
