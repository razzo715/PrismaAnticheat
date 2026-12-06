package dev.prisma.ac.data;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 0.12.1: the ids of ALL entities the client has (spawn minus destroy), of any type: boats,
 * crystals, armor stands, packet-only NPCs. The entity view ({@link ClientEntityView}) only follows
 * players and mobs.
 *
 * It is used against "decoy" hits: the vanilla client only hits entities it has. A killaura that after the real hit
 * sends one to a made-up id moved the checks' "target" (lockpoint, reaction) onto
 * an entity that does not exist, and those checks skipped. Now that hit does not move the target and badpackets flags it.
 *
 * It is valid only with the complete view: from join (the data is created before the server sends the entities; in
 * addition {@link #addAll} with those already nearby) or after a respawn/world change (the server resends them all).
 * Not after a plugin reload: the client has entities we did not see being sent.
 */
public final class SeenEntities {

    private static final int MAX_ALIVE = 20_000;

    private final Set<Integer> alive = ConcurrentHashMap.newKeySet();
    private final Set<Integer> dragons = ConcurrentHashMap.newKeySet();
    private final Map<Integer, Long> removedAt = new ConcurrentHashMap<>();
    private volatile boolean complete;

    /** SPAWN_ENTITY / SPAWN_PLAYER sent to the client. */
    public void onSpawn(int id, boolean dragon) {
        if (alive.size() >= MAX_ALIVE) {
            // should not happen (every entity has its DESTROY): stop judging
            alive.clear();
            dragons.clear();
            complete = false;
        }
        alive.add(id);
        removedAt.remove(id);
        if (dragon) {
            dragons.add(id);
        } else {
            dragons.remove(id);
        }
    }

    /** DESTROY_ENTITIES: for a while the id stays hittable (the client sees it disappear half a ping later). */
    public void onDestroy(int id, long now) {
        if (alive.remove(id)) {
            removedAt.put(id, now);
            dragons.remove(id);
        }
        if (removedAt.size() > 1024) {
            removedAt.values().removeIf(t -> now - t > 10_000L);
        }
    }

    /** Main thread, on join: the entities already nearby (in case the server sent them before the data). */
    public void addAll(Iterable<int[]> idAndDragon) {
        for (int[] e : idAndDragon) {
            onSpawn(e[0], e.length > 1 && e[1] != 0);
        }
    }

    /** New join, respawn or world change: from here on the client has only what we see being sent. */
    public void markComplete() {
        complete = true;
    }

    /** JOIN_GAME (also after a reconfiguration): the client drops all entities. */
    public void onJoinGame() {
        alive.clear();
        dragons.clear();
        removedAt.clear();
        complete = true;
    }

    public boolean isComplete() {
        return complete;
    }

    /**
     * true if the client can hit {@code id}: an entity it has, one that disappeared less than {@code graceMs} ago, or a
     * dragon part (the client gives the parts the ids from dragon+1 to dragon+8, without packets).
     */
    public boolean canTarget(int id, long now, long graceMs) {
        if (alive.contains(id)) {
            return true;
        }
        Long gone = removedAt.get(id);
        if (gone != null && now - gone <= graceMs) {
            return true;
        }
        if (!dragons.isEmpty()) {
            for (int k = 1; k <= 8; k++) {
                if (dragons.contains(id - k)) {
                    return true;
                }
            }
        }
        return false;
    }
}
