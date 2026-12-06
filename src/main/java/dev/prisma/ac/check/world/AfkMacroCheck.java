package dev.prisma.ac.check.world;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Lang;

/**
 * CHECK - Anti-AFK macros.
 *
 * <h3>What it catches</h3>
 * Being away from the keyboard is not cheating, and a player who stands still is never flagged. What is flagged is
 * the input of a macro that keeps the player "active" while nobody is there: a jump, a step forward and back, a
 * turn of the view and back, a sneak, repeated by a mod, a key-press tool or a script, also with random pauses and
 * random amounts.
 *
 * <h3>How</h3>
 * Every client tick (1.21.2+: the tick end and the keys of PLAYER_INPUT are needed) the view, the position, the
 * keys, the hand actions and the walls go to {@link AfkMacroDetector}, which splits the input into actions
 * separated by at least half a second of rest and flags:
 * <ul>
 *   <li>period: {@code periodN} intervals in a row between the starts of the actions identical to the tick;</li>
 *   <li>closed loop: the actions come back exactly where they started, view to a thousandth of a degree and
 *       position to 2 cm, for a score of {@code closedScore} ({@code turnWeight} for an action that turned the view,
 *       1 for one that only used keys); a wall, sneak or a push makes an action count for nothing;</li>
 *   <li>shape: {@code shapes} turns of the view in a row identical tick by tick;</li>
 *   <li>spin: the view turning by the same step for {@code spinTicks} ticks in a row;</li>
 *   <li>random gestures: out of combat, {@code randomSnaps} turns of the view in a row that each take a
 *       single tick from rest to rest, move one axis only and land off the grid of the player's own mouse (an
 *       anti-AFK module turning the view by random amounts); where the grid says nothing (nothing locked yet, a
 *       very large yaw), {@code pureSnaps} such turns in a row. A turn of the hand, a movement key or walking ends
 *       the count. See {@link dev.prisma.ac.check.aim.IdleAim}.</li>
 * </ul>
 * A hit tests whether someone is there: an action right after it that does not come back clears the evidence.
 *
 * <h3>Not judged</h3>
 * Vehicles, water, bubble columns and lava (and the second after), teleports and views turned by the server,
 * cinematic camera, spectators, elytra, riptide, the dead, clients before 1.21.2 and Bedrock. Movement while
 * knockback, an entity, a piston or a launch moves the body does not count as input, and the action it touches
 * cannot be a closed loop.
 *
 * <h3>Limits</h3>
 * A macro with random timing that never comes back to the same place (a random walk) looks like a person moving now
 * and then and is not caught. A controller or an arrow-key look mod holding a constant turn for a long time looks
 * like a spin: {@code spinTicks} is long for that. Random gestures: a yaw that has grown to thousands of degrees
 * (a module that never wraps it) leaves the float roundings larger than the grid, so those turns count only for
 * {@code pureSnaps}; a module that turns both axes at once or spreads a turn over two or more ticks is not this
 * rule's (the other rules may still see it).
 */
public final class AfkMacroCheck extends Check {

    /** Bench only: every rule that fired, {rule, detail}. In production null. */
    public static volatile java.util.function.Consumer<double[]> testEvents;

    /** Milliseconds after the player's last hit in which the aim is a fight's, not a macro's. */
    private static final long COMBAT_WINDOW = 3000L;

    private final AfkMacroDetector detector = new AfkMacroDetector();
    private boolean collided;
    private boolean hand;
    private boolean wasDamaged;
    /** A push threw the player into the air: the flight that follows is not input until the feet touch down. */
    private boolean launched;

    public AfkMacroCheck(PlayerData data) {
        super(data, "World", "afkmacro");
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (update.isHorizontalCollision()) {
            collided = true;
        }
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        PacketSignal.Type type = signal.getType();
        if (type == PacketSignal.Type.TICK_END) {
            endTick();
        } else if (type == PacketSignal.Type.SWING || type == PacketSignal.Type.ATTACK
                || type == PacketSignal.Type.USE || type == PacketSignal.Type.DIG_START
                || type == PacketSignal.Type.DROP) {
            hand = true;
        }
    }

    private void endTick() {
        boolean collision = collided;
        boolean usedHand = hand;
        collided = false;
        hand = false;
        boolean damaged = data.recentlyDamaged();
        boolean hit = damaged && !wasDamaged;
        wasDamaged = damaged;
        MovementContext ctx = data.getContext();
        if (!judgeable(ctx)) {
            detector.reset();
            launched = false;
            return;
        }
        boolean pushedNow = data.recentlyPushed();
        if (pushedNow) {
            launched = true;
        } else if (data.isOnGround()) {
            launched = false;
        }
        boolean pushed = pushedNow || launched || ctx.nearbyPushers > 0
                || MovementContext.recent(ctx.lastPistonAt, 1500L)
                || MovementContext.recent(ctx.lastEntitySupportAt, 1000L);
        int keys = 0;
        if (ctx.inputKnown) {
            if (ctx.inputForward > 0.0F) {
                keys |= AfkMacroDetector.KEY_FORWARD;
            } else if (ctx.inputForward < 0.0F) {
                keys |= AfkMacroDetector.KEY_BACK;
            }
            if (ctx.inputSideways > 0.0F) {
                keys |= AfkMacroDetector.KEY_LEFT;
            } else if (ctx.inputSideways < 0.0F) {
                keys |= AfkMacroDetector.KEY_RIGHT;
            }
            if (ctx.inputJump) {
                keys |= AfkMacroDetector.KEY_JUMP;
            }
        }
        detector.periodN = Math.max(5, (int) setting("periodN", 20.0));
        detector.closedScore = Math.max(10, (int) setting("closedScore", 60.0));
        detector.turnWeight = Math.max(1, Math.min(100, (int) setting("turnWeight", 3.0)));
        detector.shapeN = Math.max(3, (int) setting("shapes", 8.0));
        detector.spinN = Math.max(100, (int) setting("spinTicks", 600.0));
        detector.randomN = Math.max(10, (int) setting("randomSnaps", 40.0));
        detector.pureN = Math.max(50, (int) setting("pureSnaps", 200.0));
        dev.prisma.ac.data.SensitivityResolver sens = data.getSensitivity();
        boolean aimJudged = dev.prisma.ac.check.aim.IdleAimGate.judged(data, COMBAT_WINDOW);
        int rule = detector.tick(data.getRotation().getX(), data.getRotation().getY(), data.getLastX(),
                data.getLastY(), data.getLastZ(), collision, keys, ctx.packetSneaking, usedHand, pushed, hit,
                sens.getQuantum(), sens.getUncertainty(), aimJudged);
        if (rule != AfkMacroDetector.NONE) {
            flag(rule, detector.detail);
        }
    }

    private boolean judgeable(MovementContext ctx) {
        if (!isEnabled() || !data.supportsTickEnd() || !data.isModernClient() || data.isBedrockClient()) {
            return false;
        }
        if (data.isInVehicle() || MovementContext.recent(ctx.lastVehicleAt, 1000L)) {
            return false;
        }
        if (data.isInLiquid() || ctx.inWaterNowOrRecently() || MovementContext.recent(ctx.lastWaterAt, 1000L)
                || ctx.inBubbleColumn || MovementContext.recent(ctx.lastBubbleAt, 1000L)
                || MovementContext.recent(ctx.lastLavaAt, 1000L)) {
            return false;
        }
        if (data.recentlyTeleported() || data.viewTurnedByServer() || data.getCinematic().isCinematic()) {
            return false;
        }
        return !data.isSpectator() && !data.wasSpectatorRecently(2000L) && !data.isGliding() && !ctx.riptiding
                && !ctx.dead;
    }

    private void flag(int rule, double detail) {
        java.util.function.Consumer<double[]> sink = testEvents;
        if (sink != null) {
            sink.accept(new double[]{rule, detail});
        }
        String why;
        switch (rule) {
            case AfkMacroDetector.PERIOD:
                why = Lang.t("azioni ripetute ogni ", "actions repeated every ") + (long) detail
                        + Lang.t(" tick esatti, ", " ticks exactly, ") + detector.periodN
                        + Lang.t(" volte di fila", " times in a row");
                break;
            case AfkMacroDetector.CLOSED:
                why = Lang.t("ogni azione torna esattamente al punto di partenza (punteggio ",
                        "every action comes back exactly where it started (score ") + (long) detail + ")";
                break;
            case AfkMacroDetector.SHAPE:
                why = detector.shapeN + Lang.t(" giri di visuale identici tick per tick (",
                        " turns of the view identical tick by tick (") + (long) detail
                        + Lang.t(" tick ciascuno)", " ticks each)");
                break;
            case AfkMacroDetector.RANDOM:
                why = Lang.t("visuale girata a scatti casuali fuori dal combattimento: ",
                        "view turned in random snaps out of combat: ") + (long) detail
                        + (detector.randomPure
                        ? Lang.t(" scatti di fila in un tick, su un asse solo con l'altro fermo esatto",
                        " snaps in a row of one tick, on one axis only with the other exactly still")
                        : Lang.t(" scatti di fila in un tick, su un asse solo e fuori dalla griglia del mouse",
                        " snaps in a row of one tick, on one axis only and off the mouse grid"));
                break;
            default:
                why = Lang.t("visuale che gira dello stesso passo per ", "view turning by the same step for ")
                        + detector.spinN + Lang.t(" tick (", " ticks (")
                        + Math.round(detail * 1000.0) / 1000.0 + Lang.t(" gradi a tick)", " degrees per tick)");
                break;
        }
        increaseBuffer(1.0, 0.5, Lang.t("macro anti-AFK: ", "anti-AFK macro: ") + why);
    }
}
