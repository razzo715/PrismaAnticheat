package dev.prisma.ac.data;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry of the PlayerData. The map is concurrent because it is read by the
 * Netty threads and written by the main thread (join/quit).
 */
public final class DataManager {

    private final Map<UUID, PlayerData> players = new ConcurrentHashMap<>();

    public PlayerData create(UUID uuid, String name) {
        PlayerData data = new PlayerData(uuid, name);
        players.put(uuid, data);
        return data;
    }

    public PlayerData get(UUID uuid) {
        return players.get(uuid);
    }

    public void remove(UUID uuid) {
        players.remove(uuid);
    }

    public Collection<PlayerData> all() {
        return players.values();
    }

    public void clear() {
        players.clear();
    }
}
