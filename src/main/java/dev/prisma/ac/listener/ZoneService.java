package dev.prisma.ac.listener;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.data.CheckGate;
import dev.prisma.ac.data.PlayerData;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Worlds and regions without checks ({@code zones} section of the config).
 *
 * A parkour minigame with jump pads, an arena with kits that launch you,
 * a creative world: there some checks (or all of them) make no sense and only
 * make noise. For each world and for each WorldGuard region you write
 * which checks to turn off: names ({@code speed}), categories ({@code movement})
 * or {@code "*"} for all.
 *
 * Runs on the main thread every half second and writes the result into the
 * player's {@link CheckGate}, which the checks read from the network thread.
 * On leaving, the checks stay off for another {@code leaveGraceMs}.
 *
 * WorldGuard is used if present (7.x), without depending on it: if it is missing or
 * its API changes, the worlds remain and there is a warning in the log.
 */
public final class ZoneService {

    private final PrismaPlugin plugin;
    private volatile boolean enabled = true;
    private volatile Map<String, Set<String>> worlds = Map.of();
    private volatile Map<String, Set<String>> regions = Map.of();
    private WorldGuardHook worldGuard;
    private boolean anyZoneSet;

    public ZoneService(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    public void load(FileConfiguration config) {
        enabled = config.getBoolean("zones.enabled", true);
        CheckGate.graceMs = Math.max(0L, config.getLong("zones.leaveGraceMs", 2000L));
        worlds = readRules(config.getConfigurationSection("zones.worlds"));
        regions = readRules(config.getConfigurationSection("zones.regions"));
        worldGuard = null;
        if (!regions.isEmpty() && config.getBoolean("zones.worldguard", true)) {
            if (Bukkit.getPluginManager().getPlugin("WorldGuard") == null) {
                plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("zones.regions e' impostato ma WorldGuard non c'e': valgono solo i mondi.", "zones.regions is set but WorldGuard is missing: only worlds apply."));
            } else {
                worldGuard = WorldGuardHook.create(plugin);
            }
        }
    }

    /** name (lowercase) -> disabled entries; accepts a list or a single value. */
    static Map<String, Set<String>> readRules(ConfigurationSection section) {
        if (section == null) {
            return Map.of();
        }
        Map<String, Set<String>> map = new HashMap<>();
        for (String key : section.getKeys(false)) {
            List<String> values = section.isList(key) ? section.getStringList(key)
                    : List.of(String.valueOf(section.get(key)));
            Set<String> set = new LinkedHashSet<>();
            for (String value : values) {
                if (value != null && !value.isBlank()) {
                    set.add(CheckGate.key(value));
                }
            }
            if (!set.isEmpty()) {
                map.put(key.toLowerCase(Locale.ROOT), set);
            }
        }
        return map;
    }

    /**
     * The disabled entries for whoever is in the world {@code world} and in the regions
     * {@code regionIds}; in {@code label} where (for the staff). The pure part.
     */
    public static Set<String> resolve(String world, Collection<String> regionIds, Map<String, Set<String>> worlds,
                                      Map<String, Set<String>> regions, StringBuilder label) {
        Set<String> out = new LinkedHashSet<>();
        Set<String> byWorld = world == null ? null : worlds.get(world.toLowerCase(Locale.ROOT));
        if (byWorld != null) {
            out.addAll(byWorld);
            label.append(dev.prisma.ac.gui.Lang.t("mondo ", "world ")).append(world);
        }
        if (regionIds != null) {
            for (String id : regionIds) {
                Set<String> byRegion = regions.get(id.toLowerCase(Locale.ROOT));
                if (byRegion != null) {
                    out.addAll(byRegion);
                    label.append(label.length() > 0 ? ", " : "").append(dev.prisma.ac.gui.Lang.t("regione ", "region ")).append(id);
                }
            }
        }
        return out;
    }

    /** Main thread, every 10 ticks. */
    public void tick() {
        long now = dev.prisma.ac.util.Clock.millis();
        boolean rules = enabled && (!worlds.isEmpty() || !regions.isEmpty());
        if (!rules && !anyZoneSet) {
            for (PlayerData data : plugin.getDataManager().all()) {
                data.getGate().prune(now);
            }
            return;
        }
        boolean any = false;
        for (Player player : Bukkit.getOnlinePlayers()) {
            PlayerData data = plugin.getDataManager().get(player.getUniqueId());
            if (data == null) {
                continue;
            }
            data.getGate().prune(now);
            if (!rules) {
                data.getGate().setZone(Set.of(), "", now);
                continue;
            }
            Location location = player.getLocation();
            List<String> ids = worldGuard == null ? List.of() : worldGuard.regionsAt(location);
            StringBuilder label = new StringBuilder();
            Set<String> disabled = resolve(location.getWorld() == null ? null : location.getWorld().getName(), ids,
                    worlds, regions, label);
            data.getGate().setZone(disabled, label.toString(), now);
            any |= !disabled.isEmpty();
        }
        anyZoneSet = any;
    }

    public boolean hasWorldGuard() {
        return worldGuard != null;
    }

    /**
     * WorldGuard 7 via reflection: WorldGuard.getInstance().getPlatform()
     * .getRegionContainer().createQuery().getApplicableRegions(BukkitAdapter.adapt(location)).
     */
    static final class WorldGuardHook {
        private final PrismaPlugin plugin;
        private final Object query;
        private final Method adapt;
        private final Method applicable;
        private Method getId;
        private boolean broken;

        private WorldGuardHook(PrismaPlugin plugin, Object query, Method adapt, Method applicable) {
            this.plugin = plugin;
            this.query = query;
            this.adapt = adapt;
            this.applicable = applicable;
        }

        static WorldGuardHook create(PrismaPlugin plugin) {
            try {
                Class<?> wgClass = Class.forName("com.sk89q.worldguard.WorldGuard");
                Object wg = wgClass.getMethod("getInstance").invoke(null);
                Object platform = wgClass.getMethod("getPlatform").invoke(wg);
                Object container = platform.getClass().getMethod("getRegionContainer").invoke(platform);
                Object query = container.getClass().getMethod("createQuery").invoke(container);
                Class<?> adapter = Class.forName("com.sk89q.worldedit.bukkit.BukkitAdapter");
                Method adapt = adapter.getMethod("adapt", Location.class);
                Class<?> weLocation = Class.forName("com.sk89q.worldedit.util.Location");
                Method applicable = query.getClass().getMethod("getApplicableRegions", weLocation);
                plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("Zone: regioni di WorldGuard attive.", "Zones: WorldGuard regions active."));
                return new WorldGuardHook(plugin, query, adapt, applicable);
            } catch (Throwable error) {
                plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Zone: WorldGuard non leggibile (", "Zones: WorldGuard not readable (") + error
                        + dev.prisma.ac.gui.Lang.t("): valgono solo i mondi.", "): only worlds apply."));
                return null;
            }
        }

        List<String> regionsAt(Location location) {
            if (broken) {
                return List.of();
            }
            try {
                Object set = applicable.invoke(query, adapt.invoke(null, location));
                List<String> ids = new ArrayList<>();
                for (Object region : (Iterable<?>) set) {
                    if (getId == null) {
                        getId = region.getClass().getMethod("getId");
                    }
                    ids.add(String.valueOf(getId.invoke(region)));
                }
                return ids;
            } catch (Throwable error) {
                broken = true;
                plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Zone: lettura delle regioni di WorldGuard fallita (", "Zones: reading WorldGuard regions failed (") + error
                        + dev.prisma.ac.gui.Lang.t("): da ora valgono solo i mondi.", "): from now on only worlds apply."));
                return List.of();
            }
        }
    }
}
