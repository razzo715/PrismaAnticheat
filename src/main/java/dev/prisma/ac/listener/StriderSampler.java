package dev.prisma.ac.listener;

import dev.prisma.ac.physics.HorsePhysics;
import dev.prisma.ac.physics.StriderPhysics;
import org.bukkit.attribute.Attributable;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Steerable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * main thread, the values of a strider its rider steers, as the client has them: the horse's values
 * ({@link HorseSampler}) steered warm and cold at the strider's ridden speeds for the boost the server counts
 * ({@link StriderPhysics#mounts}), and the strider's MOVEMENT_SPEED with and without the suffocating modifier for a
 * boost only the client may hold ({@link dev.prisma.ac.physics.PigPhysics.Phantom}).
 *
 * <p>A strider that rides another one (a strider tower) is not read: its warmth also depends on the one under it.
 */
public final class StriderSampler {

    private StriderSampler() {
    }

    /** Is this a strider? */
    public static boolean isStrider(Entity vehicle) {
        return vehicle instanceof Steerable && StriderPhysics.isStrider(vehicle.getType().name());
    }

    /** The strider's values for each speed the client can have now; none when it is not a strider or not read. */
    public static List<HorsePhysics.Mount> read(Entity vehicle) {
        if (!isStrider(vehicle) || vehicle.getVehicle() != null) {
            return new ArrayList<>(0);
        }
        List<HorsePhysics.Mount> base = HorseSampler.read(vehicle);
        double[] speed = speeds(vehicle);
        if (base.isEmpty() || speed == null) {
            return new ArrayList<>(0);
        }
        Steerable strider = (Steerable) vehicle;
        return StriderPhysics.mounts(base, speed[0], speed[1], strider.getCurrentBoostTicks(),
                strider.getBoostTicks());
    }

    /**
     * The strider's MOVEMENT_SPEED without the suffocating modifier (warm) and with it (cold); null when it cannot
     * be read or the strider rides something.
     */
    public static double[] speeds(Entity vehicle) {
        if (!isStrider(vehicle) || vehicle.getVehicle() != null || !(vehicle instanceof Attributable)) {
            return null;
        }
        AttributeInstance instance = ((Attributable) vehicle).getAttribute(Attribute.MOVEMENT_SPEED);
        if (instance == null) {
            return null;
        }
        Collection<AttributeModifier> modifiers = instance.getModifiers();
        List<Double> amounts = new ArrayList<>(modifiers.size() + 1);
        List<Integer> operations = new ArrayList<>(modifiers.size() + 1);
        for (AttributeModifier modifier : modifiers) {
            if (isSuffocating(modifier)) {
                continue;
            }
            int operation;
            switch (modifier.getOperation()) {
                case ADD_NUMBER:
                    operation = StriderPhysics.ADD_VALUE;
                    break;
                case ADD_SCALAR:
                    operation = StriderPhysics.ADD_MULTIPLIED_BASE;
                    break;
                case MULTIPLY_SCALAR_1:
                    operation = StriderPhysics.ADD_MULTIPLIED_TOTAL;
                    break;
                default:
                    return null;
            }
            amounts.add(modifier.getAmount());
            operations.add(operation);
        }
        double warm = StriderPhysics.attribute(instance.getBaseValue(), doubles(amounts), ints(operations));
        amounts.add(StriderPhysics.SUFFOCATING_AMOUNT);
        operations.add(StriderPhysics.ADD_MULTIPLIED_BASE);
        double cold = StriderPhysics.attribute(instance.getBaseValue(), doubles(amounts), ints(operations));
        return new double[]{warm, cold};
    }

    /**
     * Every tick a player rides the strider: as {@link PigSampler#phantomTotal}, the length of its last boost while
     * the server holds none.
     */
    public static int phantomTotal(Entity vehicle) {
        return isStrider(vehicle) ? PigSampler.lastBoost((Steerable) vehicle) : 0;
    }

    private static boolean isSuffocating(AttributeModifier modifier) {
        try {
            return modifier.getKey() != null
                    && StriderPhysics.SUFFOCATING_NAMESPACE.equals(modifier.getKey().getNamespace())
                    && StriderPhysics.SUFFOCATING_KEY.equals(modifier.getKey().getKey());
        } catch (RuntimeException | LinkageError error) {
            return false;
        }
    }

    private static double[] doubles(List<Double> list) {
        double[] out = new double[list.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = list.get(i);
        }
        return out;
    }

    private static int[] ints(List<Integer> list) {
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = list.get(i);
        }
        return out;
    }
}
