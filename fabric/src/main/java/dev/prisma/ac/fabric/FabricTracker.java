package dev.prisma.ac.fabric;

import dev.prisma.ac.fabric.mixin.ChunkMapAccessor;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/** The server's entity tracker, for the entity anti-ESP (main thread). */
public final class FabricTracker {

    /** Implemented by the TrackedEntity mixin. */
    public interface Access {
        /** Vanilla's updatePlayer: sends the entity to the player, or removes it, as the tracker decides now. */
        void prisma$updatePlayer(ServerPlayer player);

        /** The tracker has sent the entity to the player (it is in the player's client world). */
        boolean prisma$sentTo(ServerPlayer player);
    }

    private FabricTracker() {
    }

    /** Asks the tracker to decide again whether {@code viewer} has {@code target} (after hiding or showing it). */
    static void update(Entity target, ServerPlayer viewer) {
        if (!(target.level() instanceof ServerLevel level) || viewer.level() != level) {
            return; // another world: the client does not have it anyway
        }
        Object tracked = ((ChunkMapAccessor) level.getChunkSource().chunkMap).prisma$entityMap().get(target.getId());
        if (tracked instanceof Access access) {
            access.prisma$updatePlayer(viewer);
        }
    }

    /** Has the tracker sent {@code target} to {@code viewer}'s client? null if the target is not tracked. */
    static Boolean sentTo(Entity target, ServerPlayer viewer) {
        if (!(target.level() instanceof ServerLevel level) || viewer.level() != level) {
            return null;
        }
        Object tracked = ((ChunkMapAccessor) level.getChunkSource().chunkMap).prisma$entityMap().get(target.getId());
        return tracked instanceof Access access ? access.prisma$sentTo(viewer) : null;
    }

    /** From the TrackedEntity mixin: may the tracker send (or keep) {@code target} on {@code viewer}'s client? */
    public static boolean allow(ServerPlayer viewer, Entity target, boolean alreadySent) {
        PrismaFabric mod = PrismaFabric.get();
        if (mod == null) {
            return true;
        }
        // a staffer in vanish: never sent to whoever cannot see vanished players (before the anti-ESP, which
        // would otherwise show them again as soon as they are in line of sight)
        if (target instanceof ServerPlayer player && mod.vanish() != null && mod.vanish().hiddenFrom(viewer, player)) {
            return false;
        }
        return mod.visibility() == null || mod.visibility().allowTrack(viewer, target, alreadySent);
    }
}
