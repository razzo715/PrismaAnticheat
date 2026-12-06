package dev.prisma.ac.physics;

import java.util.ArrayList;
import java.util.List;

/**
 * what is the strider's own when its rider steers it with a warped fungus on a stick, read from the mapped
 * 1.21.11 bytecode. The tick is the horse's ({@link HorsePhysics}) as for the pig ({@link PigPhysics}): the same
 * travelRidden, travel, friction, gravity, step, boost ({@code ItemBasedSteering}) and the same straight-ahead
 * input. What differs is in {@link HorsePhysics.Mount#strider} and here:
 * <ul>
 * <li>Strider.getRiddenSpeed: MOVEMENT_SPEED times 0.35F when suffocating, 0.55F otherwise, times the boost factor,
 * worked out in double;</li>
 * <li>Strider.tick, before the strider's own tick: it is suffocating unless the block at its feet or the one it
 * stands on is lava, or it touched lava at the start of its previous tick; setSuffocating adds the
 * {@code minecraft:suffocating} modifier (-0.34, ADD_MULTIPLIED_BASE) to MOVEMENT_SPEED, or takes it away;</li>
 * <li>canStandOnFluid(lava): a lava source with no lava above is a half block high floor to a strider above its
 * middle ({@link CellInfo#LAVA_FLOOR}), and a strider whose feet are in lava walks rather than swims;</li>
 * <li>Strider.floatStrider, after its tick: in lava, above the middle of a block with no lava above, it is on the
 * ground; deeper, its speed is halved and it rises by 0.05;</li>
 * <li>0.9 by 1.7 blocks, not in can_float_while_ridden.</li>
 * </ul>
 * The server's MOVEMENT_SPEED holds its own warmth; the client's warmth is worked out again each tick from where
 * the strider is, so both lanes are kept: the attribute without the modifier for a warm strider, with it for a cold
 * one ({@link #lanes}).
 */
public final class StriderPhysics {

    /** 1.21.11, the only strider that has been read. */
    public static final int PROTOCOL = HorsePhysics.PROTOCOL;

    /** Strider.getRiddenSpeed: the factor of a strider that is not suffocating. */
    public static final float WARM = 0.55F;
    /** Strider.getRiddenSpeed: the factor of a suffocating strider. */
    public static final float COLD = 0.35F;
    /** Strider.SUFFOCATING_MODIFIER: its id (namespace and path) and its amount. */
    public static final String SUFFOCATING_NAMESPACE = "minecraft";
    public static final String SUFFOCATING_KEY = "suffocating";
    public static final double SUFFOCATING_AMOUNT = -0.3400000035762787;

    /** AttributeModifier.Operation, in the game's order. */
    public static final int ADD_VALUE = 0;
    public static final int ADD_MULTIPLIED_BASE = 1;
    public static final int ADD_MULTIPLIED_TOTAL = 2;

    /** The strider modes of {@link #lanes}, in the same order. */
    private static final int[] MODES = {HorsePhysics.Mount.STRIDER_WARM, HorsePhysics.Mount.STRIDER_COLD};

    private StriderPhysics() {
    }

    public static boolean isStrider(String type) {
        return "STRIDER".equals(type);
    }

    /**
     * AttributeInstance.calculateValue for MOVEMENT_SPEED: the base plus the ADD_VALUE amounts, plus that times each
     * ADD_MULTIPLIED_BASE amount, times one plus each ADD_MULTIPLIED_TOTAL amount, kept within 0 and 1024.
     */
    public static double attribute(double base, double[] amounts, int[] operations) {
        double d0 = base;
        for (int i = 0; i < amounts.length; i++) {
            if (operations[i] == ADD_VALUE) {
                d0 += amounts[i];
            }
        }
        double d1 = d0;
        for (int i = 0; i < amounts.length; i++) {
            if (operations[i] == ADD_MULTIPLIED_BASE) {
                d1 += d0 * amounts[i];
            }
        }
        for (int i = 0; i < amounts.length; i++) {
            if (operations[i] == ADD_MULTIPLIED_TOTAL) {
                d1 *= 1.0 + amounts[i];
            }
        }
        return Double.isNaN(d1) ? 0.0 : Math.max(0.0, Math.min(1024.0, d1));
    }

    /** Strider.getRiddenSpeed: (float) (MOVEMENT_SPEED * (0.35F or 0.55F) * boostFactor). */
    public static float riddenSpeed(double movementSpeed, boolean suffocating, float factor) {
        return (float) (movementSpeed * (double) (suffocating ? COLD : WARM) * (double) factor);
    }

    /**
     * The two speed lanes ({@link PigPhysics.Phantom#mounts(List, int, double[], int[])}): a warm strider's
     * attribute times 0.55F, a cold one's times 0.35F.
     *
     * @param warmSpeed the strider's MOVEMENT_SPEED without the suffocating modifier
     * @param coldSpeed the same with it
     */
    public static double[] lanes(double warmSpeed, double coldSpeed) {
        return new double[]{warmSpeed * (double) WARM, coldSpeed * (double) COLD};
    }

    /** The strider modes of {@link #lanes}. */
    public static int[] modes() {
        return MODES.clone();
    }

    /**
     * The strider's values for each speed the client can have now: each of {@code base} steered warm and cold, at
     * the speeds of the boost the server counts ({@link PigPhysics#speeds}).
     */
    public static List<HorsePhysics.Mount> mounts(List<HorsePhysics.Mount> base, double warmSpeed, double coldSpeed,
                                                  int time, int total) {
        List<HorsePhysics.Mount> out = new ArrayList<>(base.size() * 10);
        double[] lanes = lanes(warmSpeed, coldSpeed);
        for (int i = 0; i < lanes.length; i++) {
            for (float s : PigPhysics.speedsOf(lanes[i], time, total)) {
                for (HorsePhysics.Mount m : base) {
                    HorsePhysics.Mount steered = m.steered(s, MODES[i]);
                    if (!out.contains(steered)) {
                        out.add(steered);
                    }
                }
            }
        }
        return out;
    }
}
