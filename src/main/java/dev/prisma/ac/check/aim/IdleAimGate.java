package dev.prisma.ac.check.aim;

import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;

/**
 * Where the turns of {@link IdleAim} say something about the hand on the mouse: the {@code judged}
 * argument of {@link IdleAim#tick}, for a player on the server. Kept apart from {@link IdleAim}, which has no server
 * types (the bench runs it), so that {@code afkmacro} and later {@code baritone} share one list.
 *
 * <p>Not judged: a fight (the aim checks of combat judge it), vehicles and the second after, teleports and views
 * turned by the server, the cinematic camera (a smoothing of the client), spectators and the two seconds after,
 * elytra, riptide, the dead, Bedrock (touch and aim assist, the view does not come from a mouse). Zoom, the
 * spyglass, a sensitivity change and controllers are left to {@link IdleAim}'s trusted grid.
 */
public final class IdleAimGate {

    private IdleAimGate() {
    }

    /**
     * @param combatWindowMs milliseconds after the player's last hit in which the aim belongs to a fight
     * @return true if this tick's view can be judged by {@link IdleAim}
     */
    public static boolean judged(PlayerData data, long combatWindowMs) {
        if (data.isInCombat(combatWindowMs) || data.isBedrockClient()) {
            return false;
        }
        MovementContext ctx = data.getContext();
        if (data.isInVehicle() || MovementContext.recent(ctx.lastVehicleAt, 1000L)) {
            return false;
        }
        if (data.recentlyTeleported() || data.viewTurnedByServer() || data.getCinematic().isCinematic()) {
            return false;
        }
        return !data.isSpectator() && !data.wasSpectatorRecently(2000L) && !data.isGliding() && !ctx.riptiding
                && !ctx.dead;
    }
}
