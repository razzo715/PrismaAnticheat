package dev.prisma.ac.fabric;

import dev.prisma.ac.platform.PlayerHandle;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.Locale;

/** {@link PlayerHandle} over a Fabric server player (main thread). */
public final class FabricPlayerHandle implements PlayerHandle {

    private final ServerPlayer player;

    public FabricPlayerHandle(ServerPlayer player) {
        this.player = player;
    }

    public ServerPlayer player() {
        return player;
    }

    /** Bukkit-style material name of an item: the registry path in upper case. */
    static String itemName(ItemStack stack) {
        return stack == null || stack.isEmpty() ? "AIR"
                : BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().toUpperCase(Locale.ROOT);
    }

    @Override
    public boolean isOnline() {
        return !player.hasDisconnected();
    }

    @Override
    public boolean isDead() {
        return player.isDeadOrDying();
    }

    @Override
    public boolean hasBypass() {
        return Perms.has(player, "prisma.bypass");
    }

    @Override
    public boolean isCreativeOrSpectator() {
        return player.isCreative() || player.isSpectator();
    }

    @Override
    public boolean isFlying() {
        return player.getAbilities().flying;
    }

    @Override
    public boolean isGliding() {
        return player.isFallFlying();
    }

    @Override
    public boolean isInsideVehicle() {
        return player.isPassenger();
    }

    @Override
    public boolean canFly() {
        return player.getAbilities().mayfly;
    }

    @Override
    public int ping() {
        return player.connection == null ? 0 : player.connection.latency();
    }

    @Override
    public double[] location() {
        return new double[]{player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot()};
    }

    @Override
    public float width() {
        return player.getBbWidth();
    }

    @Override
    public float height() {
        return player.getBbHeight();
    }

    @Override
    public boolean teleport(double x, double y, double z, float yaw, float pitch) {
        if (player.connection == null) {
            return false;
        }
        player.connection.teleport(x, y, z, yaw, pitch);
        return true;
    }

    @Override
    public boolean insideBorder(double x, double z) {
        return player.level().getWorldBorder().isWithinBounds(new net.minecraft.world.phys.Vec3(x, player.getY(), z));
    }

    @Override
    public void setVelocity(double x, double y, double z) {
        player.setDeltaMovement(x, y, z);
        player.needsSync = true; // the server sends the velocity at the end of the tick
    }

    @Override
    public void leaveVehicle() {
        player.stopRiding();
    }

    @Override
    public void closeInventory() {
        player.closeContainer();
    }

    @Override
    public float fallDistance() {
        return (float) player.fallDistance;
    }

    @Override
    public void setFallDistance(float blocks) {
        player.fallDistance = blocks;
    }

    @Override
    public boolean offhandTotem() {
        return player.getOffhandItem().is(Items.TOTEM_OF_UNDYING);
    }

    @Override
    public int stashOffhandTotem() {
        ItemStack totem = player.getOffhandItem();
        if (!totem.is(Items.TOTEM_OF_UNDYING)) {
            return -1;
        }
        Inventory inventory = player.getInventory();
        int free = -1;
        for (int slot = 9; slot <= 35; slot++) {
            if (inventory.getItem(slot).isEmpty()) {
                free = slot;
                break;
            }
        }
        if (free < 0) {
            return -1;
        }
        inventory.setItem(free, totem.copy());
        player.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
        player.inventoryMenu.sendAllDataToRemote();
        return free;
    }

    @Override
    public void consumeTotem(int slot) {
        ItemStack stashed = player.getInventory().getItem(slot);
        if (stashed.is(Items.TOTEM_OF_UNDYING)) {
            stashed.shrink(1);
        }
    }

    @Override
    public void restoreTotem(int slot) {
        Inventory inventory = player.getInventory();
        ItemStack stashed = inventory.getItem(slot);
        if (player.getOffhandItem().isEmpty() && stashed.is(Items.TOTEM_OF_UNDYING)) {
            player.setItemInHand(InteractionHand.OFF_HAND, stashed.copy());
            inventory.setItem(slot, ItemStack.EMPTY);
            player.inventoryMenu.sendAllDataToRemote();
        }
    }

    @Override
    public int craftingGridItems() {
        if (player.containerMenu != player.inventoryMenu) {
            return 0;
        }
        int items = 0;
        for (int i = InventoryMenu.CRAFT_SLOT_START; i < InventoryMenu.CRAFT_SLOT_END; i++) {
            ItemStack item = player.inventoryMenu.getSlot(i).getItem();
            if (!item.isEmpty()) {
                items += item.getCount();
            }
        }
        return items;
    }

    @Override
    public String itemInUse() {
        ItemStack using = player.getUseItem();
        return using.isEmpty() ? "?" : itemName(using).toLowerCase(Locale.ROOT);
    }
}
