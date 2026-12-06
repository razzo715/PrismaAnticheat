package dev.prisma.ac.esp;

import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.Equipment;
import com.github.retrooper.packetevents.protocol.player.EquipmentSlot;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityEquipment;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import dev.prisma.ac.data.PlayerData;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * when a player's client sees an opponent raise the shield. From the packets that go out to the player:
 * the equipment (a shield in the main or the off hand) and the entity data (the living entity's "using an item"
 * flag, index 8, and the hand in use). When the shield goes up, right after that packet is on its way a marked PING
 * follows: its PONG says in which client tick the shield was seen ({@code AutoWeaponCheck} A). The same packets as
 * {@link FakeStatsFilter}, which only rewrites health and durability: the flags reach the client as they are.
 * Network thread of the player.
 */
public final class ShieldWatch {

    /** Index of the living entity's flags in the entity data (stable since 1.17). */
    private static final int LIVING_FLAGS_INDEX = 8;
    private static final int MAIN_SHIELD = 1;
    private static final int OFF_SHIELD = 2;
    private static final int USING = 4;
    private static final int OFFHAND_ACTIVE = 8;

    /** per player: entity id -> the bits above */
    private final Map<UUID, Map<Integer, Integer>> state = new ConcurrentHashMap<>();

    public void forget(UUID uuid) {
        state.remove(uuid);
    }

    public void onPacketSend(PacketSendEvent event, UUID uuid, PlayerData data) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Server.RESPAWN || type == PacketType.Play.Server.JOIN_GAME) {
            state.remove(uuid);
            return;
        }
        if (data == null) {
            return;
        }
        if (type == PacketType.Play.Server.DESTROY_ENTITIES) {
            Map<Integer, Integer> m = state.get(uuid);
            if (m != null) {
                for (int id : new WrapperPlayServerDestroyEntities(event).getEntityIds()) {
                    m.remove(id);
                }
            }
            return;
        }
        if (type == PacketType.Play.Server.ENTITY_EQUIPMENT) {
            WrapperPlayServerEntityEquipment w = new WrapperPlayServerEntityEquipment(event);
            int id = w.getEntityId();
            if (id == data.getEntityId()) {
                return;
            }
            Map<Integer, Integer> m = viewer(uuid);
            int before = m.getOrDefault(id, 0);
            int after = before;
            for (Equipment e : w.getEquipment()) {
                boolean shield = e.getItem() != null && e.getItem().getType() == ItemTypes.SHIELD;
                if (e.getSlot() == EquipmentSlot.MAIN_HAND) {
                    after = shield ? after | MAIN_SHIELD : after & ~MAIN_SHIELD;
                } else if (e.getSlot() == EquipmentSlot.OFF_HAND) {
                    after = shield ? after | OFF_SHIELD : after & ~OFF_SHIELD;
                }
            }
            update(event, data, m, id, before, after);
            return;
        }
        if (type == PacketType.Play.Server.ENTITY_METADATA) {
            WrapperPlayServerEntityMetadata w = new WrapperPlayServerEntityMetadata(event);
            int id = w.getEntityId();
            if (id == data.getEntityId()) {
                return;
            }
            for (EntityData<?> d : w.getEntityMetadata()) {
                if (d.getIndex() == LIVING_FLAGS_INDEX && d.getValue() instanceof Byte flags) {
                    Map<Integer, Integer> m = viewer(uuid);
                    int before = m.getOrDefault(id, 0);
                    int after = before & ~(USING | OFFHAND_ACTIVE);
                    if ((flags & 1) != 0) {
                        after |= USING;
                    }
                    if ((flags & 2) != 0) {
                        after |= OFFHAND_ACTIVE;
                    }
                    update(event, data, m, id, before, after);
                    return;
                }
            }
        }
    }

    private Map<Integer, Integer> viewer(UUID uuid) {
        Map<Integer, Integer> m = state.computeIfAbsent(uuid, u -> new ConcurrentHashMap<>());
        if (m.size() > 512) {
            m.clear(); // entities never destroyed (a long session): start over
        }
        return m;
    }

    private static boolean raised(int bits) {
        if ((bits & USING) == 0) {
            return false;
        }
        return (bits & OFFHAND_ACTIVE) != 0 ? (bits & OFF_SHIELD) != 0 : (bits & MAIN_SHIELD) != 0;
    }

    private static void update(PacketSendEvent event, PlayerData data, Map<Integer, Integer> m, int id, int before,
                               int after) {
        if (after == 0) {
            m.remove(id);
        } else {
            m.put(id, after);
        }
        boolean was = raised(before);
        boolean now = raised(after);
        if (now && !was) {
            // after the packet is on its way: the PING follows it, its PONG comes when the client saw the shield
            event.getTasksAfterSend().add(() -> data.getAutoWeaponCheck().onShieldShown(id,
                    data.getTransactions().sendMarker()));
        } else if (was && !now) {
            data.getAutoWeaponCheck().onShieldLowered(id);
        }
    }
}
