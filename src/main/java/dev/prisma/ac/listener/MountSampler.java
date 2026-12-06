package dev.prisma.ac.listener;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.data.PlayerData;
import org.bukkit.Bukkit;
import org.bukkit.attribute.Attributable;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 0.12: for whoever rides a horse (or donkey, mule, skeleton/zombie horse,
 * camel), the things the mountspeed check cannot read from the network
 * thread: the real speed of THAT mount (MOVEMENT_SPEED attribute,
 * potions included, the maximum of the last second and a half: the client sees
 * drops half a ping later), whether it is on ice, whether it is in water. Main thread,
 * every two ticks.
 */
public final class MountSampler {

    private static final long HOLD_MS = 1500L;

    private final PrismaPlugin plugin;
    /** player -> {held speed, since when, mount}. */
    private final Map<UUID, double[]> held = new HashMap<>();

    public MountSampler(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    public void tick() {
        long now = dev.prisma.ac.util.Clock.millis();
        for (Player player : Bukkit.getOnlinePlayers()) {
            PlayerData data = plugin.getDataManager().get(player.getUniqueId());
            if (data == null) {
                continue;
            }
            Entity vehicle = player.getVehicle();
            if (!(vehicle instanceof org.bukkit.entity.AbstractHorse) || vehicle instanceof org.bukkit.entity.Llama) {
                held.remove(player.getUniqueId());
                data.getMountSpeedCheck().sample(-1, false, false, 0.0, false, false, now);
                continue;
            }
            double speed = speed(vehicle);
            double[] h = held.get(player.getUniqueId());
            if (h == null || (int) h[2] != vehicle.getEntityId() || speed >= h[0] || now - (long) h[1] > HOLD_MS) {
                h = new double[]{speed, now, vehicle.getEntityId()};
                held.put(player.getUniqueId(), h);
            }
            boolean camel = vehicle.getType().name().contains("CAMEL");
            data.getMountSpeedCheck().sample(vehicle.getEntityId(), speed > 0.0, camel, Math.max(speed, h[0]),
                    onIce(vehicle), inWater(vehicle), now);
        }
        if (held.size() > 256) {
            held.keySet().removeIf(uuid -> Bukkit.getPlayer(uuid) == null);
        }
    }

    private static double speed(Entity vehicle) {
        try {
            AttributeInstance attribute = ((Attributable) vehicle).getAttribute(Attribute.MOVEMENT_SPEED);
            return attribute == null ? 0.0 : attribute.getValue();
        } catch (Throwable missing) {
            return 0.0; // unknown attribute: the check stays silent
        }
    }

    /** Ice (packed, blue and frosted too) under the mount. */
    private static boolean onIce(Entity vehicle) {
        BoundingBox box = vehicle.getBoundingBox();
        if (box == null || vehicle.getWorld() == null) {
            return false;
        }
        int y = (int) Math.floor(box.getMinY() - 0.2);
        double[] xs = {box.getMinX(), box.getMaxX()};
        double[] zs = {box.getMinZ(), box.getMaxZ()};
        for (double x : xs) {
            for (double z : zs) {
                Block block = vehicle.getWorld().getBlockAt((int) Math.floor(x), y, (int) Math.floor(z));
                if (block != null && block.getType().name().contains("ICE")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean inWater(Entity vehicle) {
        try {
            return vehicle.isInWater();
        } catch (Throwable old) {
            return vehicle.getLocation().getBlock().isLiquid();
        }
    }
}
