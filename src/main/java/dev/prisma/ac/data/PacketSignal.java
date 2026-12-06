package dev.prisma.ac.data;

/**
 * A raw signal extracted from a packet, passed to the checks.
 *
 * The listener does not judge: it reads the packet, fills this object and
 * forwards it. This way the detection logic stays in one place only.
 */
public final class PacketSignal {

    public enum Type {
        /** Change of the held slot. value = slot. */
        SLOT_CHANGE,
        /** Start/stop of sprint or sneak. value = 1 on, 0 off. */
        SPRINT_STATE,
        SNEAK_STATE,
        /** Spectator packet. */
        SPECTATE,
        /** The client declares flying in its abilities. value = 1 if it declares flight. */
        ABILITIES_FLIGHT,
        // 0.12: JUMP_BOOST removed. The value alone is not enough (what matters is which
        // action carries it): it now goes straight to BadPacketsCheck.onEntityAction.
        /** Non-numeric rotation or position. */
        NOT_A_NUMBER,

        // ---- order of packets within a tick (combat) ----
        /** Hit on an entity (value = entity id). */
        ATTACK,
        /** Arm animation (every left click sends it). Value: 0 main hand, 1 off hand. */
        SWING,
        /** Use: item in the air, item on a block, interaction with an entity. */
        USE,
        /** End of using an item (shield lowered, bow released). */
        RELEASE_USE,
        /** Start of digging a block: the swings that follow are not clicks. */
        DIG_START,
        /** End of digging. Value: 1 the block is broken (FINISHED), 0 the digging is cancelled. */
        DIG_END,
        /**
         * 0.12.1: item dropped (Q key, Ctrl+Q). If the hand was not empty the client sends the arm swing RIGHT
         * AFTER (Minecraft.handleKeybinds), which is not a click.
         */
        DROP,
        /** Client movement/rotation (excluding the 1.17+ duplicates). */
        MOVE,
        /** Client tick end (1.21.2+): the exact boundary between ticks. */
        TICK_END,
        /**
         * v9.3: tick end of a 1.8 client (ViaVersion). The 1.8 client
         * sends a movement packet EVERY tick, even when standing still, and it is
         * the last one of the tick: it is an exact clock. Used only by reach B
         * (the other per-tick checks stay off for old clients).
         */
        LEGACY_TICK,
        /**
         * Tick end of a 1.9 - 1.21.1 client: its movement packet, which it sends at the end of the tick but only in
         * the ticks in which it moved or turned. value = 1 if the window it closes is surely ONE client tick (see
         * PlayerData.isTickCertain), 0 if ticks standing still may be merged in it: the per-tick checks that
         * accept this signal judge only the certain ones and restart their history on the others.
         */
        PACKET_TICK
    }

    private final Type type;
    private final int value;

    public PacketSignal(Type type, int value) {
        this.type = type;
        this.value = value;
    }

    public Type getType() {
        return type;
    }

    public int getValue() {
        return value;
    }
}
