package dev.prisma.ac.compat;

import org.bukkit.inventory.ItemStack;

import java.lang.reflect.Method;

/**
 * 0.12: the attack reach of the held item.
 *
 * Since 1.21.11 an item can have the {@code attack_range} component
 * (minimum and maximum reach, hitbox margin). The spear has it out of
 * the box: 2-4.5 blocks, margin 0.125. The server accepts hits with that
 * reach, so the reach check must use it instead of the attribute's 3 blocks,
 * and datapacks or plugins can give it to any item.
 *
 * On Paper the real component is read (via reflection: the plugin also runs
 * on Spigot, which does not have that API). Without the API: spears get the
 * vanilla values, other items nothing.
 */
public final class ItemReach {

    /** Vanilla spear: maximum reach and hitbox margin. */
    public static final double SPEAR_REACH = 4.5;
    public static final double SPEAR_MARGIN = 0.125;

    private static volatile boolean resolved;
    private static Method getData;
    private static Object attackRangeType;
    private static Method maxReach;
    private static Method hitboxMargin;

    private ItemReach() {
    }

    /** {maximum reach, hitbox margin} of the item, or null if it has none of its own. */
    public static double[] of(ItemStack item) {
        if (item == null) {
            return null;
        }
        resolve();
        if (getData != null) {
            try {
                Object range = getData.invoke(item, attackRangeType);
                if (range != null) {
                    return new double[]{((Number) maxReach.invoke(range)).doubleValue(),
                            ((Number) hitboxMargin.invoke(range)).doubleValue()};
                }
                return null; // Paper: the component says everything, including "no reach of its own"
            } catch (Throwable broken) {
                getData = null; // API changed: from here on the vanilla values
            }
        }
        String type = item.getType() == null ? "" : item.getType().name();
        return type.endsWith("SPEAR") ? new double[]{SPEAR_REACH, SPEAR_MARGIN} : null;
    }

    private static void resolve() {
        if (resolved) {
            return;
        }
        synchronized (ItemReach.class) {
            if (resolved) {
                return;
            }
            try {
                Class<?> types = Class.forName("io.papermc.paper.datacomponent.DataComponentTypes");
                Class<?> valued = Class.forName("io.papermc.paper.datacomponent.DataComponentType$Valued");
                Class<?> range = Class.forName("io.papermc.paper.datacomponent.item.AttackRange");
                Object type = types.getField("ATTACK_RANGE").get(null);
                Method data = ItemStack.class.getMethod("getData", valued);
                Method max = range.getMethod("maxReach");
                Method margin = range.getMethod("hitboxMargin");
                attackRangeType = type;
                maxReach = max;
                hitboxMargin = margin;
                getData = data;
            } catch (Throwable absent) {
                getData = null; // Spigot or old Paper
            }
            resolved = true;
        }
    }
}
