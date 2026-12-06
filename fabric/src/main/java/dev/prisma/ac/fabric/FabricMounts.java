package dev.prisma.ac.fabric;

import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.util.Clock;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.animal.equine.Llama;
import net.minecraft.world.phys.AABB;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * For whoever rides a horse (or donkey, mule, skeleton/zombie horse, camel), what the mountspeed check cannot
 * read from the network thread, as the plugin's MountSampler: the real speed of THAT mount (the maximum of the
 * last second and a half: the client sees drops half a ping later), ice under it, water. Every two ticks.
 */
final class FabricMounts {

    private static final long HOLD_MS = 1500L;

    private final PrismaFabric mod;
    /** player -> {held speed, since when, mount}. */
    private final Map<UUID, double[]> held = new HashMap<>();

    FabricMounts(PrismaFabric mod) {
        this.mod = mod;
    }

    void tick(MinecraftServer server) {
        long now = Clock.millis();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            PlayerData data = mod.dataManager().get(player.getUUID());
            if (data == null) {
                continue;
            }
            Entity vehicle = player.getVehicle();
            if (!(vehicle instanceof AbstractHorse horse) || vehicle instanceof Llama) {
                held.remove(player.getUUID());
                data.getMountSpeedCheck().sample(-1, false, false, 0.0, false, false, now);
                continue;
            }
            double speed = horse.getAttributeValue(Attributes.MOVEMENT_SPEED);
            double[] h = held.get(player.getUUID());
            if (h == null || (int) h[2] != vehicle.getId() || speed >= h[0] || now - (long) h[1] > HOLD_MS) {
                h = new double[]{speed, now, vehicle.getId()};
                held.put(player.getUUID(), h);
            }
            boolean camel = PrismaFabric.bukkitTypeName(vehicle).contains("CAMEL");
            data.getMountSpeedCheck().sample(vehicle.getId(), speed > 0.0, camel, Math.max(speed, h[0]),
                    onIce(vehicle), vehicle.isInWater(), now);
        }
        if (held.size() > 256) {
            held.keySet().removeIf(uuid -> server.getPlayerList().getPlayer(uuid) == null);
        }
    }

    /** Ice (packed, blue and frosted too) under the mount. */
    private static boolean onIce(Entity vehicle) {
        AABB box = vehicle.getBoundingBox();
        int y = (int) Math.floor(box.minY - 0.2);
        double[] xs = {box.minX, box.maxX};
        double[] zs = {box.minZ, box.maxZ};
        for (double x : xs) {
            for (double z : zs) {
                BlockPos pos = new BlockPos((int) Math.floor(x), y, (int) Math.floor(z));
                if (FabricBlockWorld.blockName(vehicle.level().getBlockState(pos)).contains("ICE")) {
                    return true;
                }
            }
        }
        return false;
    }
}
