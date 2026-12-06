package dev.prisma.ac.listener;

import dev.prisma.ac.physics.HorsePhysics;
import dev.prisma.ac.physics.PigPhysics;
import org.bukkit.attribute.Attributable;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Steerable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * main thread, the values of a pig its rider steers, as the client has them: the horse's values
 * ({@link HorseSampler}) steered at the pig's ridden speed for the boost the server counts
 * ({@link PigPhysics#speeds}), and the length of the pig's last boost for a boost only the client may hold
 * ({@link PigPhysics.Phantom}).
 */
public final class PigSampler {

    /** Pigs whose last boost length is kept (the oldest seen goes first). */
    private static final int REMEMBERED = 4096;
    /** The last boost length of the pigs seen boosting. */
    private static final Map<UUID, Integer> LAST = Collections.synchronizedMap(
            new LinkedHashMap<UUID, Integer>(64, 0.75F, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<UUID, Integer> eldest) {
                    return size() > REMEMBERED;
                }
            });

    private PigSampler() {
    }

    /** Is this a pig (and not a strider, the other steerable animal)? */
    public static boolean isPig(Entity vehicle) {
        return vehicle instanceof Steerable && PigPhysics.isPig(vehicle.getType().name());
    }

    /** The pig's values for each speed the client can have now; none when the entity is not a pig. */
    public static List<HorsePhysics.Mount> read(Entity vehicle) {
        List<HorsePhysics.Mount> out = new ArrayList<>(6);
        if (!isPig(vehicle)) {
            return out;
        }
        List<HorsePhysics.Mount> base = HorseSampler.read(vehicle);
        double speed = movementSpeed(vehicle);
        if (base.isEmpty() || Double.isNaN(speed)) {
            return out;
        }
        Steerable pig = (Steerable) vehicle;
        for (float s : PigPhysics.speeds(speed, pig.getCurrentBoostTicks(), pig.getBoostTicks())) {
            for (HorsePhysics.Mount m : base) {
                out.add(m.steered(s));
            }
        }
        return out;
    }

    /** The pig's MOVEMENT_SPEED, NaN when it cannot be read. */
    public static double movementSpeed(Entity vehicle) {
        if (!(vehicle instanceof Attributable)) {
            return Double.NaN;
        }
        AttributeInstance instance = ((Attributable) vehicle).getAttribute(Attribute.MOVEMENT_SPEED);
        return instance == null ? Double.NaN : instance.getValue();
    }

    /**
     * Every tick a player rides the pig: the length of its boost while the server counts one is kept; without one,
     * the length of the last one is what a client that sees the pig again holds.
     *
     * @return the pig's last boost length while the server holds no boost, 0 otherwise or when not known
     */
    public static int phantomTotal(Entity vehicle) {
        if (!isPig(vehicle)) {
            return 0;
        }
        return lastBoost((Steerable) vehicle);
    }

    /** {@link #phantomTotal} for any animal steered with an item (the strider's is the same). */
    static int lastBoost(Steerable animal) {
        int total = animal.getBoostTicks();
        if (total > 0) {
            LAST.put(animal.getUniqueId(), total);
            return 0;
        }
        Integer last = LAST.get(animal.getUniqueId());
        return last == null ? 0 : last;
    }
}
