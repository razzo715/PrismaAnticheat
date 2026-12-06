package dev.prisma.ac.listener;

import dev.prisma.ac.physics.HorsePhysics;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.attribute.Attributable;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.util.ArrayList;
import java.util.List;

/**
 * main thread, the values of a horse, a donkey or a mule its rider steers, as the client has them
 * ({@link HorsePhysics.Mount}): the attributes the horse's physics reads and the effects on the horse itself.
 */
public final class HorseSampler {

    /** false once the tag could not be read: both answers are tried. */
    private static volatile boolean tagApi = true;

    private HorseSampler() {
    }

    /**
     * The horse's values; two of them when it is not known whether the type floats with a rider in water (the
     * can_float_while_ridden tag), none when the entity is not a horse with attributes.
     */
    public static List<HorsePhysics.Mount> read(Entity vehicle) {
        List<HorsePhysics.Mount> out = new ArrayList<>(2);
        if (!(vehicle instanceof Attributable) || !(vehicle instanceof LivingEntity)) {
            return out;
        }
        Attributable a = (Attributable) vehicle;
        LivingEntity living = (LivingEntity) vehicle;
        float speed = (float) value(a, Attribute.MOVEMENT_SPEED, 0.225);
        double jump = value(a, Attribute.JUMP_STRENGTH, 0.7);
        double gravity = value(a, Attribute.GRAVITY, 0.08);
        double step = value(a, Attribute.STEP_HEIGHT, 0.6);
        double water = value(a, Attribute.WATER_MOVEMENT_EFFICIENCY, 0.0);
        double movement = value(a, Attribute.MOVEMENT_EFFICIENCY, 0.0);
        // EntityDimensions are floats; the scale and the baby size are in the box already
        float width = (float) vehicle.getWidth();
        float height = (float) vehicle.getHeight();
        int jumpBoost = amplifier(living, PotionEffectType.JUMP_BOOST);
        int levitation = amplifier(living, PotionEffectType.LEVITATION);
        boolean slowFalling = living.hasPotionEffect(PotionEffectType.SLOW_FALLING);
        boolean dolphins = living.hasPotionEffect(PotionEffectType.DOLPHINS_GRACE);
        boolean weaving = living.hasPotionEffect(PotionEffectType.WEAVING);
        Boolean floats = floats(vehicle.getType());
        for (boolean f : floats == null ? new boolean[]{true, false} : new boolean[]{floats}) {
            out.add(new HorsePhysics.Mount(speed, jump, gravity, step, width, height, jumpBoost, levitation,
                    slowFalling, dolphins, weaving, water, movement, f));
        }
        return out;
    }

    private static double value(Attributable entity, Attribute attribute, double fallback) {
        AttributeInstance instance = entity.getAttribute(attribute);
        return instance == null ? fallback : instance.getValue();
    }

    private static int amplifier(LivingEntity entity, PotionEffectType type) {
        PotionEffect effect = entity.getPotionEffect(type);
        return effect == null ? -1 : effect.getAmplifier();
    }

    /** Is the type in the can_float_while_ridden tag? null when the tag cannot be read. */
    private static Boolean floats(EntityType type) {
        if (!tagApi) {
            return null;
        }
        try {
            Tag<EntityType> tag = Bukkit.getTag(Tag.REGISTRY_ENTITY_TYPES,
                    NamespacedKey.minecraft("can_float_while_ridden"), EntityType.class);
            if (tag == null) {
                return null;
            }
            return tag.isTagged(type);
        } catch (RuntimeException | LinkageError error) {
            tagApi = false;
            return null;
        }
    }
}
