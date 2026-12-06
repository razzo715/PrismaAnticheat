package dev.prisma.ac.compat;

import org.bukkit.inventory.ItemStack;

import java.lang.reflect.Method;

/**
 * 0.12.1: how much an item slows you down while it is being used (eating, drinking, bow, shield...).
 *
 * Since 1.21.11 this is decided by the item's {@code use_effects} component ({@code speed_multiplier}, 0.2 by
 * default): the client multiplies the inputs by that value instead of the old fixed 0.2. Plugins and datapacks
 * can change it on any item: with a fixed 0.2, a higher value would give false flags, a lower one
 * a free margin.
 *
 * On Paper the real component is read (via reflection, like {@link ItemReach}: the plugin also runs on
 * Spigot). Without the API: 0.2.
 */
public final class ItemUseSpeed {

    /** The default vanilla slowdown. */
    public static final float VANILLA = 0.2F;

    private static volatile boolean resolved;
    private static Method getData;
    private static Object useEffectsType;
    private static Method speedMultiplier;

    private ItemUseSpeed() {
    }

    /** The input multiplier while the item is in use. */
    public static float of(ItemStack item) {
        if (item == null) {
            return VANILLA;
        }
        resolve();
        if (getData != null) {
            try {
                Object effects = getData.invoke(item, useEffectsType);
                if (effects != null) {
                    float value = ((Number) speedMultiplier.invoke(effects)).floatValue();
                    return Float.isFinite(value) ? Math.max(0.0F, value) : VANILLA;
                }
            } catch (Throwable broken) {
                getData = null; // API changed: from here on the vanilla value
            }
        }
        return VANILLA;
    }

    private static void resolve() {
        if (resolved) {
            return;
        }
        synchronized (ItemUseSpeed.class) {
            if (resolved) {
                return;
            }
            try {
                Class<?> types = Class.forName("io.papermc.paper.datacomponent.DataComponentTypes");
                Class<?> valued = Class.forName("io.papermc.paper.datacomponent.DataComponentType$Valued");
                Class<?> effects = Class.forName("io.papermc.paper.datacomponent.item.UseEffects");
                Object type = types.getField("USE_EFFECTS").get(null);
                Method data = ItemStack.class.getMethod("getData", valued);
                Method speed = effects.getMethod("speedMultiplier");
                useEffectsType = type;
                speedMultiplier = speed;
                getData = data;
            } catch (Throwable absent) {
                getData = null; // Spigot or Paper before 1.21.11
            }
            resolved = true;
        }
    }
}
