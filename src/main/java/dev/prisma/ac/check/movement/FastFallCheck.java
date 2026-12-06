package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.prediction.Prediction;
import dev.prisma.ac.util.Clock;

/**
 * CHECK - Fast Fall (0.12): falling faster than gravity allows.
 *
 * <h3>Why a dedicated check was needed</h3>
 * The prediction engine says, every tick, how far down one could
 * get starting from the previous tick's velocity
 * ({@link Prediction#getDownwardOffset()}), and {@code simulation} adds it up
 * as advantage. But a FastFall done the way clients do it (during the
 * fall the vertical velocity is set to a fixed value, -1.0, -0.6...)
 * produces only ONE impossible tick: the first one, the velocity jump.
 * From the next tick on the client falls with real physics starting from the new
 * velocity, and the engine, which follows the real velocity, no longer finds
 * anything. A single tick is a +1 in the simulation buffer, which decays by
 * 0.01 per tick: by the next fall (a few seconds later) it is already back to zero.
 * Tested on the bench: FastFall at -1.0 and at -0.6, zero flags.
 *
 * <h3>What is looked at</h3>
 * Every airborne tick in which the descent exceeds the physical limit by
 * {@code minOffset} blocks is an EVENT (a downward velocity jump that
 * vanilla never makes: not even a lagging client, which the engine already
 * covers with {@code ticks}). Events are counted over a long window
 * ({@code spanMs}, 5 minutes): {@code minEvents} events = flag. A
 * large velocity jump (beyond {@code bigOffset}) counts double.
 *
 * <h3>What does NOT count</h3>
 * Server damage and knockback (the engine knows them, and after damage it stays quiet for
 * 1.5 s), teleports, vehicles, allowed flight, elytra, ladders, water and
 * liquids, creative, the landing tick (judged by {@code step}).
 * Does not punish by default.
 */
public final class FastFallCheck extends Check {

    private final long[] events = new long[8];
    private final int[] weights = new int[8];
    private int index;

    public FastFallCheck(PlayerData data) {
        super(data, "Movement", "fastfall");
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }
        Prediction prediction = data.getPrediction();
        MovementContext c = data.getContext();
        if (prediction == null || !prediction.isPredictable() || prediction.isConfirmedByExactEngine()
                || prediction.isGroundAtEnd()
                || data.recentlyDamaged() || data.recentlyTeleported() || data.isInVehicle()
                || data.canFlyLegitimately() || data.isGliding() || data.isGlidingPacket() || c.creative
                || c.onClimbableNowOrRecently() || c.inWaterNowOrRecently() || data.isInLiquid()) {
            return;
        }
        double offset = prediction.getDownwardOffset();
        if (offset < setting("minOffset", 0.25)) {
            return;
        }
        long now = Clock.millis();
        int weight = offset >= setting("bigOffset", 0.8) ? 2 : 1;
        events[index] = now;
        weights[index] = weight;
        index = (index + 1) % events.length;
        long span = (long) setting("spanMs", 300_000.0);
        int score = 0;
        for (int i = 0; i < events.length; i++) {
            if (events[i] != 0L && now - events[i] <= span) {
                score += weights[i];
            }
        }
        data.debug(dev.prisma.ac.gui.Lang.t("&7fastfall: discesa oltre la fisica di ", "&7fastfall: descent beyond physics by ") + MathUtil.round(offset, 3) + dev.prisma.ac.gui.Lang.t(" (peso ", " (weight ") + weight
                + dev.prisma.ac.gui.Lang.t(", totale ", ", total ") + score + ")");
        if (score >= (int) setting("minEvents", 4.0)) {
            java.util.Arrays.fill(events, 0L);
            fail(dev.prisma.ac.gui.Lang.t("caduta piu' veloce della gravita': ", "fall faster than gravity: ") + score + dev.prisma.ac.gui.Lang.t(" punti di salto di velocita' in ", " velocity-jump points in ")
                    + (span / 1000L) + dev.prisma.ac.gui.Lang.t(" s (ultimo: ", " s (last: ") + MathUtil.round(offset, 2) + dev.prisma.ac.gui.Lang.t(" blocchi oltre il limite)", " blocks over the limit)"));
        }
    }
}
