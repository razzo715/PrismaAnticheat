package dev.prisma.ac.esp;

import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityType;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.Equipment;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityEquipment;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import dev.prisma.ac.platform.ConfigView;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntSupplier;

/**
 * v9: FAKE HEALTH AND ARMOR for others.
 *
 * The server sends every client the exact health of all the players (and
 * mobs) around it, and the exact durability of their armor: the vanilla
 * client doesn't show them, "health ESP" mods do. Here, before they go out:
 * <ul>
 *   <li>health becomes a fixed value ({@code value}); at 0 it stays 0, otherwise
 *       the death animation wouldn't start. Players' absorption (yellow hearts)
 *       becomes 0. With {@code real: true} the real one is
 *       sent;</li>
 *   <li>the equipment of others arrives at full durability and, if
 *       requested, with quantity 1 (how many golden apples they hold).</li>
 * </ul>
 * Never touched: the player themself and the vehicle they're on (its health is
 * shown in the bar). Entity types are learned from spawn packets.
 */
public final class FakeStatsFilter {

    /** Index of health in the data of every LivingEntity (stable since 1.17). */
    private static final int HEALTH_INDEX = 9;
    /** Past this index, for a player, the only float is absorption. */
    private static final int LIVING_LAST_INDEX = 14;

    private static final byte KIND_PLAYER = 1;
    private static final byte KIND_LIVING = 2;

    private volatile boolean healthEnabled;
    private volatile boolean realHealth;
    private volatile float fakeValue = 20.0f;
    private volatile boolean players = true;
    private volatile boolean mobs;
    private volatile boolean equipmentEnabled;
    private volatile boolean hideDurability = true;
    private volatile boolean hideCount = true;

    /** per player: entity id -> type (network thread only). */
    private final Map<UUID, Map<Integer, Byte>> kinds = new ConcurrentHashMap<>();

    public void load(ConfigView config) {
        String p = "antiEsp.health.";
        this.healthEnabled = config.getBoolean(p + "enabled", true);
        this.realHealth = config.getBoolean(p + "real", false);
        this.fakeValue = (float) config.getDouble(p + "value", 20.0);
        this.players = config.getBoolean(p + "players", true);
        this.mobs = config.getBoolean(p + "mobs", false);
        String e = "antiEsp.equipment.";
        this.equipmentEnabled = config.getBoolean(e + "enabled", true);
        this.hideDurability = config.getBoolean(e + "hideDurability", true);
        this.hideCount = config.getBoolean(e + "hideCount", true);
    }

    public void forget(UUID uuid) {
        kinds.remove(uuid);
    }

    /**
     * @param selfId   entity id of the receiving player
     * @param vehicle  id of the vehicle they're on, -1 if none
     */
    public void onPacketSend(PacketSendEvent event, UUID uuid, int selfId, IntSupplier vehicle) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Server.SPAWN_ENTITY) {
            WrapperPlayServerSpawnEntity w = new WrapperPlayServerSpawnEntity(event);
            EntityType et = w.getEntityType();
            byte kind = 0;
            if (et == EntityTypes.PLAYER) {
                kind = KIND_PLAYER;
            } else if (et != null && EntityTypes.isTypeInstanceOf(et, EntityTypes.LIVINGENTITY)) {
                kind = KIND_LIVING;
            }
            Map<Integer, Byte> m = kinds.computeIfAbsent(uuid, u -> new ConcurrentHashMap<>());
            if (kind != 0) {
                m.put(w.getEntityId(), kind);
            } else {
                m.remove(w.getEntityId());
            }
            return;
        }
        if (type == PacketType.Play.Server.SPAWN_PLAYER) {
            kinds.computeIfAbsent(uuid, u -> new ConcurrentHashMap<>())
                    .put(new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnPlayer(event)
                            .getEntityId(), KIND_PLAYER);
            return;
        }
        if (type == PacketType.Play.Server.DESTROY_ENTITIES) {
            Map<Integer, Byte> m = kinds.get(uuid);
            if (m != null) {
                for (int id : new WrapperPlayServerDestroyEntities(event).getEntityIds()) {
                    m.remove(id);
                }
            }
            return;
        }
        if (type == PacketType.Play.Server.RESPAWN || type == PacketType.Play.Server.JOIN_GAME) {
            kinds.remove(uuid);
            return;
        }
        if (type == PacketType.Play.Server.ENTITY_METADATA) {
            if (!healthEnabled || realHealth) {
                return;
            }
            WrapperPlayServerEntityMetadata w = new WrapperPlayServerEntityMetadata(event);
            int id = w.getEntityId();
            if (id == selfId || id == vehicle.getAsInt()) {
                return;
            }
            Byte kind = kindOf(uuid, id);
            if (kind == null || (kind == KIND_PLAYER && !players) || (kind == KIND_LIVING && !mobs)) {
                return;
            }
            if (spoofMetadata(w.getEntityMetadata(), kind == KIND_PLAYER, fakeValue)) {
                event.markForReEncode(true);
            }
            return;
        }
        if (type == PacketType.Play.Server.ENTITY_EQUIPMENT) {
            if (!equipmentEnabled) {
                return;
            }
            WrapperPlayServerEntityEquipment w = new WrapperPlayServerEntityEquipment(event);
            int id = w.getEntityId();
            if (id == selfId) {
                return;
            }
            boolean changed = false;
            for (Equipment eq : w.getEquipment()) {
                ItemStack item = eq.getItem();
                if (item == null || item.isEmpty()) {
                    continue;
                }
                changed |= spoofItem(item, hideDurability, hideCount);
            }
            if (changed) {
                event.markForReEncode(true);
            }
        }
    }

    private Byte kindOf(UUID uuid, int id) {
        Map<Integer, Byte> m = kinds.get(uuid);
        return m == null ? null : m.get(id);
    }

    /** Fake health (and player absorption). true if it changed something. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static boolean spoofMetadata(List<EntityData<?>> data, boolean player, float value) {
        boolean changed = false;
        for (EntityData entry : data) {
            if (entry.getType() != EntityDataTypes.FLOAT || !(entry.getValue() instanceof Float)) {
                continue;
            }
            float current = (Float) entry.getValue();
            if (entry.getIndex() == HEALTH_INDEX) {
                if (current > 0.0f && current != value) {
                    entry.setValue(value);
                    changed = true;
                }
            } else if (player && entry.getIndex() > LIVING_LAST_INDEX && current != 0.0f) {
                entry.setValue(0.0f); // absorption
                changed = true;
            }
        }
        return changed;
    }

    /** Full durability and quantity 1. true if it changed something. */
    static boolean spoofItem(ItemStack item, boolean durability, boolean count) {
        boolean changed = false;
        try {
            if (durability && item.isDamageableItem() && item.getDamageValue() != 0) {
                item.setDamageValue(0);
                changed = true;
            }
        } catch (Throwable ignored) {
            // item without durability components
        }
        if (count && item.getAmount() > 1) {
            item.setAmount(1);
            changed = true;
        }
        return changed;
    }
}
