package dev.prisma.ac.check.packet;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;

/**
 * CHECK 14 - Bad packets.
 *
 * Ideas taken from Grim (the BadPacketsA..Z family). Grim is GPL-3.0, so, as
 * with AntiCheatAddition, I read what it checks and rewrote it from scratch.
 *
 * <h3>Why these checks are worth more than all the others</h3>
 * Every other check in this project estimates a probability: "this movement
 * is too regular", "this ratio is too constant". They have thresholds, and
 * thresholds get things wrong.
 *
 * These do not. Here we check whether the client sent something that the
 * vanilla client <b>never sends</b>. There is no threshold to tune and no
 * unlucky player: either the packet is impossible or it is not. That is why
 * they trigger immediately, without a buffer.
 *
 * <h3>The signals</h3>
 * <ul>
 *   <li><b>duplicate slot</b> — the client sends the slot change only when the
 *       slot really changes. The same number twice in a row means that
 *       something is sending packets in its place.</li>
 *   <li><b>repeated sprint or sneak state</b> — same logic: two "start
 *       sprint" without a "stop" in between do not exist.</li>
 *   <li><b>spectator packet outside spectator mode</b>.</li>
 *   <li><b>absurd values</b> inside the actions (for example a huge
 *       jump boost): fields that the client always fills with zero.</li>
 *   <li><b>non-numeric numbers</b> — NaN or infinite rotations or positions.
 *       I used to discard them silently, which meant that a client sending
 *       them went unnoticed.</li>
 *   <li><b>tick end never arrived</b> (0.12, tickEnd) — a 1.21.2+ client
 *       that moves without ever sending ClientTickEnd; since 0.12.1 also one
 *       that stops sending it after having sent it.</li>
 *   <li><b>skipped PINGs</b> (0.12.1, pongSkip) — the reply to a newer PING
 *       while the previous ones remain unanswered.</li>
 *   <li><b>hits on entities the client does not have</b> (0.12.1, attackUnknown) —
 *       the "decoys" aimed at made-up ids.</li>
 * </ul>
 *
 * <h3>0.12: one switch per signal</h3>
 * Each signal has a name (slot, sprint, flight...) that appears in the alert
 * ("flight: volo dichiarato...") and a switch in the config with the same
 * name ({@code checkFlight: 0}). The check is punishable and has no buffer: if
 * a single signal causes problems on a server (a proxy, a ViaVersion
 * combination) you turn off that one, not the whole check.
 *
 * The signals that compare the client with the SERVER state (flight granted,
 * spectator mode) take ping into account: the server state changes
 * immediately, the client finds out half a ping later.
 */
public final class BadPacketsCheck extends Check {

    private int lastSlot = -1;
    private boolean sprinting;
    private boolean sneaking;
    private boolean sprintKnown;
    private boolean sneakKnown;

    public BadPacketsCheck(PlayerData data) {
        super(data, "BadPackets", "badpackets");
    }

    /**
     * v8: after a respawn the client restarts with sprint and sneak off.
     * 0.12: the slot is forgotten too (death, world change, join).
     */
    public void resetActionStates() {
        sprintKnown = false;
        sneakKnown = false;
        lastSlot = -1;
        // 0.12: the action numbering belongs to the client's world, and a
        // new world starts again from 1
        lastSequence = -1;
        sequenceResetAt = dev.prisma.ac.util.Clock.millis();
    }

    // ------------------------------------------------------------------
    // 0.12: sequence numbers (1.19+ clients)
    //
    // Item use, placement, digging start and finish carry a number
    // that the vanilla client takes from a world counter: +1 on every
    // action, never repeated, never going backwards. Whoever builds these packets by
    // hand (scaffold, nuker, "packet-based" fast break) often writes 0 or
    // a fixed number into it. Digging cancellation, drop and release
    // do NOT use the counter (they send 0): they are not inspected.
    // ------------------------------------------------------------------

    private int lastSequence = -1;
    private long sequenceResetAt;
    private long lastSequenceAt;
    private int sequenceHits;

    public void onSequence(String action, int sequence) {
        if (!isEnabled() || !data.isModernClient() || data.isBedrockClient()) {
            // old clients: the number is written by ViaVersion, not by the client
            return;
        }
        int last = lastSequence;
        lastSequence = sequence;
        if (last < 0 || sequence > last) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        if (now - sequenceResetAt < graceWindow()) {
            // respawn or world change: the packets sent before still carry
            // the numbers of the old world, the ones after start again from 1
            return;
        }
        if (now - lastSequenceAt < (long) setting("sequenceWindowMs", 60000.0)) {
            sequenceHits++;
        } else {
            sequenceHits = 1;
        }
        lastSequenceAt = now;
        String info = action + dev.prisma.ac.gui.Lang.t(" con sequenza ", " with sequence ") + sequence + dev.prisma.ac.gui.Lang.t(" dopo la ", " after ") + last;
        int needed = (int) setting("sequenceCount", 2.0);
        if (sequenceHits >= needed) {
            sequenceHits = 0;
            flag("sequence", info);
        } else {
            data.debug("&7badpackets " + info + " (" + sequenceHits + dev.prisma.ac.gui.Lang.t(" di ", " of ") + needed + ")");
        }
    }

    // ------------------------------------------------------------------
    // 0.12: NoRotate
    //
    // When the server teleports the player with an absolute rotation,
    // the vanilla client confirms and IMMEDIATELY after sends position and rotation:
    // the rotation is exactly the imposed one (the pitch clamped to +-90).
    // NoRotate modules keep the player's rotation and send that one back.
    // The imposed rotation is read at MONITOR priority (TeleportMonitor):
    // it is the one the client really receives, even if another plugin has
    // changed or cancelled the packet. Relative rotations and passengers
    // (the client does not apply the rotation) are not judged.
    // ------------------------------------------------------------------

    /** Teleports sent with an absolute rotation: id -> {yaw, pitch}. */
    private final java.util.Map<Integer, float[]> teleportRotations = new java.util.LinkedHashMap<>();
    /** Rotation the next movement must have (after a confirmation), or null. */
    private float[] expectedRotation;
    private long lastRotateAt;
    private int rotateHits;

    public synchronized void onTeleportSent(int id, float yaw, float pitch, boolean absoluteRotation) {
        if (!absoluteRotation || !Float.isFinite(yaw) || !Float.isFinite(pitch) || pitch < -90f || pitch > 90f) {
            teleportRotations.remove(id);
            return;
        }
        teleportRotations.put(id, new float[]{yaw, pitch});
        while (teleportRotations.size() > 20) {
            teleportRotations.remove(teleportRotations.keySet().iterator().next());
        }
    }

    public synchronized void onTeleportConfirm(int id) {
        onTeleportConfirm(id, true);
    }

    /** 0.12.1: {@code replyFollows} false for 26.3+ clients: the next movement is not the reply, nothing to judge. */
    public synchronized void onTeleportConfirm(int id, boolean replyFollows) {
        float[] rotation = teleportRotations.remove(id);
        expectedRotation = replyFollows ? rotation : null;
    }

    /** The first movement after a teleport confirmation. */
    public synchronized void onFlying(boolean hasRotation, float yaw, float pitch) {
        float[] expected = expectedRotation;
        if (expected == null) {
            return;
        }
        expectedRotation = null;
        if (!isEnabled() || !hasRotation || data.isLegacyCombatClient() || data.isBedrockClient()
                || !Float.isFinite(yaw) || !Float.isFinite(pitch)) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        if (data.isInVehicle() || now - data.getContext().lastVehicleAt < graceWindow()) {
            return; // passenger: the client keeps its own rotation
        }
        double yawOff = Math.abs(((yaw - expected[0]) % 360.0 + 540.0) % 360.0 - 180.0);
        double pitchOff = Math.abs(pitch - expected[1]);
        if (yawOff < 0.01 && pitchOff < 0.01) {
            return;
        }
        if (now - lastRotateAt < (long) setting("rotateWindowMs", 600000.0)) {
            rotateHits++;
        } else {
            rotateHits = 1;
        }
        lastRotateAt = now;
        String info = dev.prisma.ac.gui.Lang.t("rotazione del teletrasporto ignorata (NoRotate): mandata ", "teleport rotation ignored (NoRotate): sent ") + round(yaw) + "/" + round(pitch)
                + dev.prisma.ac.gui.Lang.t(", imposta ", ", set ") + round(expected[0]) + "/" + round(expected[1]);
        int needed = (int) setting("rotateCount", 2.0);
        if (rotateHits >= needed) {
            rotateHits = 0;
            flag("rotate", info);
        } else {
            data.debug("&7badpackets " + info + " (" + rotateHits + dev.prisma.ac.gui.Lang.t(" di ", " of ") + needed + ")");
        }
    }

    private static String round(float value) {
        return String.valueOf(Math.round(value * 10.0) / 10.0);
    }

    /**
     * 0.12: the server changed the held slot (plugins, 1.21.4+ pick block).
     * The client applies it and sends it back: the slot we knew is no
     * longer the client's one.
     */
    public void onServerSlot() {
        lastSlot = -1;
    }

    /** Placement with a face that does not exist (the faces are 0..5). */
    public void onInvalidFace(int faceId) {
        if (isEnabled()) {
            flag("face", dev.prisma.ac.gui.Lang.t("faccia del blocco inesistente=", "nonexistent block face=") + faceId);
        }
    }

    /**
     * 0.12: the "jump" field of the actions. The vanilla client fills it ONLY
     * in the horse jump (the charge bar, 0..100); in all the other
     * actions (sprint, sneak, elytra, horse inventory, jump end...)
     * it sends 0. Before, up to 100 was accepted on any action.
     */
    public void onEntityAction(boolean horseJump, int jumpBoost) {
        if (!isEnabled()) {
            return;
        }
        if (horseJump) {
            if (jumpBoost < 0 || jumpBoost > setting("maxJumpBoost", 100.0)) {
                flag("jumpBoost", dev.prisma.ac.gui.Lang.t("salto a cavallo=", "horse jump=") + jumpBoost);
            }
        } else if (jumpBoost != 0) {
            flag("jumpBoost", "jumpBoost=" + jumpBoost + dev.prisma.ac.gui.Lang.t(" in un'azione che non e' un salto a cavallo", " in an action that is not a horse jump"));
        }
    }

    /**
     * 0.12: drop, stack drop, use release (bow, shield, food) and
     * hand swap travel in the digging packet but do not concern a
     * block: the vanilla client ALWAYS sends them with position 0,0,0 and face 0
     * (down). Other values are written only by whoever builds the packet by hand.
     * Excluded: 1.8 clients (ViaVersion) and Bedrock: their packets are translated
     * by a proxy, not by the client.
     */
    public void onItemAction(String action, int x, int y, int z, int face) {
        if (!isEnabled() || data.isLegacyCombatClient() || data.isBedrockClient()) {
            return;
        }
        if (x != 0 || y != 0 || z != 0 || face != 0) {
            flag("digAction", action + dev.prisma.ac.gui.Lang.t(" con blocco ", " with block ") + x + "," + y + "," + z + dev.prisma.ac.gui.Lang.t(" faccia ", " face ") + face);
        }
    }

    /**
     * 0.12: out-of-order PONG. The vanilla client answers PINGs on its
     * main thread, in the order they arrive, and TCP does not reorder them: the
     * reply to an old PING cannot arrive after the reply to a newer
     * one. If it happens, the client is holding back and reshuffling the replies
     * (ping spoof, fake lag). It has to repeat (pongOrderCount times within
     * pongOrderWindowMs): whoever does it, does it all the time.
     */
    public void onPongOutOfOrder(long seq, long newerAcked) {
        if (!isEnabled() || data.isBedrockClient()) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        if (now - lastPongOrderAt < (long) setting("pongOrderWindowMs", 30000.0)) {
            pongOrderHits++;
        } else {
            pongOrderHits = 1;
        }
        lastPongOrderAt = now;
        String info = dev.prisma.ac.gui.Lang.t("risposta al PING ", "reply to PING ") + seq + dev.prisma.ac.gui.Lang.t(" arrivata dopo quella del ", " arrived after the one for ") + newerAcked;
        int needed = (int) setting("pongOrderCount", 2.0);
        if (pongOrderHits >= needed) {
            pongOrderHits = 0;
            flag("pongOrder", info);
        } else {
            data.debug("&7badpackets " + info + " (" + pongOrderHits + dev.prisma.ac.gui.Lang.t(" di ", " of ") + needed + ")");
        }
    }

    private long lastPongOrderAt;
    private int pongOrderHits;

    /**
     * 0.12.1: skipped PINGs. The vanilla client answers every PING, in order: the reply to a newer one
     * while the previous ones remain unanswered means it held those back. It is used to turn off the checks
     * that wait for the reply to a specific PING (totem, inventory): the tracker now considers them seen anyway,
     * and it is flagged here. Like pongOrder: pongSkipCount times within pongSkipWindowMs.
     */
    public void onPongSkipped(long seq, int skipped) {
        if (!isEnabled() || data.isBedrockClient()) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        if (now - lastPongSkipAt < (long) setting("pongSkipWindowMs", 60000.0)) {
            pongSkipHits++;
        } else {
            pongSkipHits = 1;
        }
        lastPongSkipAt = now;
        String info = dev.prisma.ac.gui.Lang.t("risposta al PING ", "reply to PING ") + seq + dev.prisma.ac.gui.Lang.t(" saltandone ", " skipping ") + skipped + dev.prisma.ac.gui.Lang.t(" prima", " earlier ones");
        int needed = Math.max(1, (int) setting("pongSkipCount", 2.0));
        if (pongSkipHits >= needed) {
            pongSkipHits = 0;
            flag("pongSkip", info);
        } else {
            data.debug("&7badpackets " + info + " (" + pongSkipHits + dev.prisma.ac.gui.Lang.t(" di ", " of ") + needed + ")");
        }
    }

    private long lastPongSkipAt;
    private int pongSkipHits;

    /**
     * 0.12.1: hit on an entity the client does not have (see SeenEntities). The vanilla client only hits what
     * it sees; a killaura that sends a decoy to a made-up id after the real hit used to move the checks' target
     * (now it no longer does). attackUnknownCount times within attackUnknownWindowMs. Excluded: Bedrock, clients
     * before 1.21.2 (ViaVersion may have its own entities), and players who joined before a reload.
     */
    public void onAttackUnknown(int entityId) {
        if (!isEnabled()) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        if (now - lastUnknownAt < (long) setting("attackUnknownWindowMs", 20000.0)) {
            unknownHits++;
        } else {
            unknownHits = 1;
        }
        lastUnknownAt = now;
        String info = dev.prisma.ac.gui.Lang.t("colpo all'entita' ", "hit on entity ") + entityId + dev.prisma.ac.gui.Lang.t(" che il client non ha", " that the client does not have");
        int needed = Math.max(1, (int) setting("attackUnknownCount", 3.0));
        if (unknownHits >= needed) {
            unknownHits = 0;
            flag("attackUnknown", info + " (" + needed + dev.prisma.ac.gui.Lang.t(" volte)", " times)"));
        } else {
            data.debug("&7badpackets " + info + " (" + unknownHits + dev.prisma.ac.gui.Lang.t(" di ", " of ") + needed + ")");
        }
    }

    private long lastUnknownAt;
    private int unknownHits;

    /**
     * 0.12: tick end never arrived. Since 1.21.2 the vanilla client sends
     * ClientTickEnd at the end of EVERY tick, from the first to the last. Without
     * it, the per-tick checks (timer B, killaura post, autoarmor, triggerbot...)
     * stay silently off: whoever blocks it (a "disabler") turns them all off.
     * It is flagged after {@code tickEndMoves} movements without any, then every
     * {@code tickEndRepeatMoves} if it continues. Only 1.21.2+ clients of KNOWN
     * version: old clients join through ViaVersion (which fakes it on time, or
     * not), an unknown version is not judged, Bedrock ones are translated by Geyser.
     * Whoever stops AFTER having sent it: {@link #onMovesAfterLastTickEnd}.
     */
    public void onMoveWithoutTickEnd(long moves) {
        if (!isEnabled() || data.isBedrockClient()
                || data.getClientProtocol() < PlayerData.PROTOCOL_1_21_2) {
            return;
        }
        long first = Math.max(20L, (long) setting("tickEndMoves", 200.0));
        long repeat = Math.max(first, (long) setting("tickEndRepeatMoves", 2400.0));
        if (moves == first || (moves > first && (moves - first) % repeat == 0L)) {
            flag("tickEnd", moves + dev.prisma.ac.gui.Lang.t(" movimenti senza nessuna fine del tick (client 1.21.2+, protocollo ", " movements without any tick end (client 1.21.2+, protocol ")
                    + data.getClientProtocol() + ")");
        }
    }

    /**
     * 0.12.1: the tick end was there and then disappeared. The vanilla client sends at most one movement per
     * tick (plus those preceding a use in the air): {@code tickEndStopMoves} movements in a row without a tick
     * end mean it is blocking it. Before, timer B saw only one (at 4) and that was not enough for its buffer:
     * killaura post, autoarmor, triggerbot and the other per-tick checks stayed off. Then every
     * {@code tickEndRepeatMoves}. Same switch (checkTickEnd) and same exclusions as the "never sent" one.
     */
    public void onMovesAfterLastTickEnd(int moves) {
        if (!isEnabled() || data.isBedrockClient()
                || data.getClientProtocol() < PlayerData.PROTOCOL_1_21_2) {
            return;
        }
        long first = Math.max(10L, (long) setting("tickEndStopMoves", 40.0));
        long repeat = Math.max(first, (long) setting("tickEndRepeatMoves", 2400.0));
        if (moves == first || (moves > first && (moves - first) % repeat == 0L)) {
            flag("tickEnd", moves + dev.prisma.ac.gui.Lang.t(" movimenti dopo l'ultima fine del tick (smessa di mandare, protocollo ", " movements after the last tick end (stopped sending it, protocol ")
                    + data.getClientProtocol() + ")");
        }
    }

    /**
     * v4: absurd position - beyond the world border (30 million) or a jump
     * of tens of blocks in a single tick without teleport, vehicle,
     * elytra or trident. The vanilla server puts the player back, but
     * the client sending it is making up the position.
     */
    public void onPosition(double x, double y, double z, double deltaXZ, double deltaY) {
        if (!isEnabled()) {
            return;
        }
        if (Math.abs(x) > 3.0e7 || Math.abs(z) > 3.0e7 || Math.abs(y) > 2.0e7) {
            flag("position", dev.prisma.ac.gui.Lang.t("posizione fuori dal mondo", "position outside the world"));
            return;
        }
        if (data.recentlyTeleported() || data.isInVehicle() || data.isGliding() || data.isGlidingPacket()
                || data.getContext().riptiding || data.canFlyLegitimately() || data.recentlyPushed()) {
            return;
        }
        double limit = setting("maxMove", 20.0);
        if (deltaXZ > limit || Math.abs(deltaY) > limit * 2.0) {
            // v8: no longer immediate. A plugin teleport that does not
            // go through the vanilla packet, or a lost respawn, can produce
            // ONE long jump; a client that makes up positions produces many.
            long now = dev.prisma.ac.util.Clock.millis();
            String info = dev.prisma.ac.gui.Lang.t("spostamento di ", "move of ") + Math.round(Math.max(deltaXZ, Math.abs(deltaY))) + dev.prisma.ac.gui.Lang.t(" blocchi in un tick", " blocks in one tick");
            if (now - lastBigMoveAt < (long) setting("bigMoveWindowMs", 10000.0)) {
                bigMoves++;
            } else {
                bigMoves = 1;
            }
            lastBigMoveAt = now;
            if (bigMoves >= (int) setting("bigMoveCount", 2.0)) {
                bigMoves = 0;
                flag("position", info);
            } else {
                data.debug("&7badpackets " + info + dev.prisma.ac.gui.Lang.t(" (1 di ", " (1 of ") + (int) setting("bigMoveCount", 2.0) + ")");
            }
        }
    }

    private long lastBigMoveAt;
    private int bigMoves;

    @Override
    public void onPacketSignal(PacketSignal signal) {
        if (!isEnabled()) {
            return;
        }

        switch (signal.getType()) {
            case SLOT_CHANGE:
                if (signal.getValue() < 0 || signal.getValue() > 8) {
                    // v4: the hotbar has 9 slots, 0..8. The client does not send other values.
                    flag("slot", dev.prisma.ac.gui.Lang.t("slot inesistente=", "nonexistent slot=") + signal.getValue());
                    break;
                }
                if (signal.getValue() == lastSlot) {
                    flag("slot", dev.prisma.ac.gui.Lang.t("slot duplicato=", "duplicate slot=") + signal.getValue());
                }
                lastSlot = signal.getValue();
                break;

            case SPRINT_STATE: {
                boolean now = signal.getValue() == 1;
                if (sprintKnown && now == sprinting) {
                    flag("sprint", dev.prisma.ac.gui.Lang.t("sprint ripetuto=", "repeated sprint=") + now);
                }
                sprinting = now;
                sprintKnown = true;
                break;
            }

            case SNEAK_STATE: {
                boolean now = signal.getValue() == 1;
                if (sneakKnown && now == sneaking) {
                    flag("sneak", dev.prisma.ac.gui.Lang.t("sneak ripetuto=", "repeated sneak=") + now);
                }
                sneaking = now;
                sneakKnown = true;
                break;
            }

            case SPECTATE:
                // 0.12: also "recently a spectator". Staff switching
                // from spectator to survival while clicking a player in the
                // spectator menu send the packet before knowing about the change.
                if (!data.isSpectator() && !data.wasSpectatorRecently(graceWindow())) {
                    flag("spectate", dev.prisma.ac.gui.Lang.t("spectate fuori dalla modalita' spettatore", "spectate outside spectator mode"));
                }
                break;

            case ABILITIES_FLIGHT:
                // The client declares it is flying but the server has not granted it.
                // 0.12: not even recently. The server flag is sampled every 2
                // ticks and knows nothing about ping: if staff remove flight
                // (/fly off, gamemode change) while the player presses space
                // twice, their "flight" starts before they know they cannot
                // do it. It was a punishable flag on an innocent player.
                if (signal.getValue() == 1 && !data.canFlyLegitimately()
                        && !data.couldFlyRecently(graceWindow())) {
                    flag("flight", dev.prisma.ac.gui.Lang.t("volo dichiarato senza permesso", "flight declared without permission"));
                }
                break;

            case NOT_A_NUMBER:
                flag("nan", dev.prisma.ac.gui.Lang.t("rotazione o posizione non numerica", "non-numeric rotation or position"));
                break;

            case ATTACK:
                // v4: hitting oneself. The client cannot aim at
                // its own entity (the ray starts inside its bounding box and
                // skips it), so the packet is built by hand.
                if (signal.getValue() == data.getEntityId() && data.getEntityId() >= 0) {
                    flag("selfHit", dev.prisma.ac.gui.Lang.t("attacco a se stesso", "attack on itself"));
                }
                break;

            default:
                break;
        }
    }

    /**
     * How long a state removed by the server (flight, spectator) is
     * still valid: at least graceMs, and in any case two pings plus half a second.
     */
    private long graceWindow() {
        long base = (long) setting("graceMs", 1000.0);
        return Math.max(base, 2L * Math.max(0, data.getTransactionPing()) + 500L);
    }

    /**
     * Flags if the signal is on ({@code check<Nome>: 1}, all of them by
     * default). The signal name goes in front of the reason, so from the alert
     * you know which switch to turn off.
     */
    private void flag(String type, String info) {
        String key = "check" + Character.toUpperCase(type.charAt(0)) + type.substring(1);
        if (setting(key, 1.0) < 0.5) {
            data.debug("&7badpackets " + type + dev.prisma.ac.gui.Lang.t(" (spento): ", " (off): ") + info);
            return;
        }
        fail(type + ": " + info);
    }
}
