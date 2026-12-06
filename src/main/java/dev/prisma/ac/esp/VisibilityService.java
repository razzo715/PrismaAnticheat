package dev.prisma.ac.esp;

import dev.prisma.ac.PrismaPlugin;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Tameable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.projectiles.ProjectileSource;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Entity anti-ESP: instead of detecting it, it takes the data away from it.
 *
 * ESP cannot be detected by the server: drawing a box around a
 * player produces no packet at all. What can be done is not to
 * send the client what it could not see. If the player (or the mob,
 * or the item) behind the wall does not exist in the client's memory, the ESP
 * has nothing to draw.
 *
 * <h3>v9</h3>
 * <ul>
 *   <li>also mobs, dropped items, armor stands and item frames (configurable);</li>
 *   <li>the line of sight GOES THROUGH the blocks you can see through (glass,
 *       leaves, fences, slabs...): before, a player behind a window
 *       disappeared;</li>
 *   <li>it is tested from where the eyes will be a few ticks from now (whoever turns
 *       the corner sees the opponent appear in time), on several points of the
 *       target's box (whoever pokes out from an edge is seen);</li>
 *   <li>hiding a player NO LONGER removes them from the TAB list;</li>
 *   <li>never hidden: whoever is close, whoever glows (Glowing), the vehicle and the
 *       passengers, your own animals, bosses, whoever just hit you;
 *       players in spectator mode see everything.</li>
 * </ul>
 *
 * <h3>v11 staff: sight as in Minecraft ({@link SightModel})</h3>
 * <ul>
 *   <li>a proper block-by-block ray: before, a ray that entered a
 *       glass or leaf block got "stuck" and after 8 attempts the
 *       mob counted as visible even behind a wall (every mob behind a
 *       tree or a glass wall was visible with the ESP);</li>
 *   <li>slabs, stairs, walls, beds, carpets stop the view where their
 *       shape is (before, they never stopped it); leaves only if there are more
 *       than three in a row; lava below the surface;</li>
 *   <li>the mob is looked at on its box, enlarged and moved to where it will be a
 *       few ticks from now: it comes out from behind a corner already visible;</li>
 *   <li>the third-person camera (F5) counts as eyes;</li>
 *   <li>once the compute budget runs out, whoever has been hidden too long without being
 *       rechecked is shown again (before, they could stay invisible);</li>
 *   <li>{@code prisma.esp.bypass} is now declared (default: nobody):
 *       before, OPs had it without knowing and did not see the anti-ESP.</li>
 * </ul>
 *
 * <h3>0.12.1: no flashes when an entity arrives</h3>
 * <ul>
 *   <li>The server sends an entity to the client as soon as it enters its range: a
 *       mob spawning in a cave, a chunk loading, a mob
 *       walking in. The normal check hid it on the next pass
 *       (every {@code stagger} ticks): for 1-3 ticks the client had it, and the ESP
 *       showed it for a moment. On Paper ({@code PlayerTrackEntityEvent},
 *       {@link PaperTrackListener}) the decision is made at the moment the server
 *       is about to send it, with the same eyes as the normal check: if it cannot
 *       be seen the send is cancelled, and the next pass actually hides it
 *       (hideEntity outside the server's tracker). On Spigot it stays as
 *       before.</li>
 *   <li>Compute budget exhausted: an entity hidden and not rechecked for
 *       too long is shown again only within {@code STARVE_SHOW_DISTANCE} blocks
 *       (it can attack); farther away it stays hidden until its turn comes
 *       (hidden ones are checked first). Before, it became visible again
 *       for a moment even at the bottom of a cave.</li>
 * </ul>
 */
public final class VisibilityService implements Listener, EspPacketListener.TabGuard {

    private final PrismaPlugin plugin;

    private volatile boolean enabled;
    private boolean hidePlayers = true;
    private boolean hideMobs = true;
    private boolean hideItems = true;
    private boolean hideDecorations = true;
    private double maxDistance = 64.0;
    private double entityDistance = 48.0;
    /**
     * 0.12: from 8 to 2 blocks. Within 8 blocks everything was shown, walls
     * included: the mobs of a cave 3-8 blocks below the feet reached
     * the ESP. Within 2 (the reach of a hit) it stays "always visible" for
     * safety; beyond that the line of sight decides, which with predicted eyes,
     * enlarged box and 0.7 s of grace makes nobody appear
     * late (bench bancoEsp, scenarios and random matches).
     */
    private double alwaysVisible = 2.0;
    private long graceMillis = 700L;
    private int stagger = 2;
    private int rayBudget = 4000;
    private boolean thirdPerson = true;
    private int tickCounter;

    /** margin around the target (blocks) */
    private static final double MARGIN = 0.3;
    /** how far the "predicted" target can move (blocks) */
    private static final double MAX_SHIFT = 2.0;
    /** blocks traversed per ray, on average: the budget in rays becomes a budget in blocks */
    private static final int VOXELS_PER_RAY = 32;
    /** hidden and not rechecked for this long (budget exhausted): shown again */
    private static final long STARVE_MILLIS = 300L;
    /** 0.12.1: ...but only within this distance (blocks): farther away it waits for its check, hidden */
    private static final double STARVE_SHOW_DISTANCE = 16.0;
    /** 0.12.1: how long the send of an entity that arrives unseen stays blocked, waiting for the normal pass */
    private static final long TRACK_BLOCK_MILLIS = 500L;
    /** 0.12: far targets are rechecked less often, and are not shown again due to budget starvation before this */
    private static final long STARVE_FAR_MILLIS = 2500L;

    /**
     * 0.12: beyond this distance the check is "coarse" (fewer points,
     * only eyes and predicted eyes) and repeats every {@code farIntervalMs}.
     * The anti-ESP range reaches the server's tracking distance
     * (spigot.yml, entity-tracking-range: default 96 for monsters and
     * animals, 128 for players): before, it stopped at 48/64 and everything
     * that was farther away, sent by the server anyway, remained available to the ESP.
     */
    private double farDistance = 40.0;
    private long farIntervalMs = 400L;
    /** server tracking distances per category (players, animals, monsters, misc, display, other) */
    private final Map<String, Integer> trackingRanges = new HashMap<>();
    /** 0.12.1: the same per world (spigot.yml can change them in world-settings.<world>), read on first use */
    private final Map<String, Map<String, Integer>> worldRanges = new HashMap<>();
    /** spigot.yml, to read the distances of worlds loaded after startup */
    private org.bukkit.configuration.file.YamlConfiguration spigotConfig;
    /** 0.12.1 (performance): the tracking distance per world and entity type, computed once */
    private final Map<String, java.util.EnumMap<org.bukkit.entity.EntityType, Integer>> typeRanges = new HashMap<>();

    /**
     * 0.12.1 (performance): the entities to check in each world, split by chunk column, read ONCE
     * per tick. Before, each player did its own search (getNearbyEntities) in a box of 260
     * blocks over the whole height: in the load test with 20 bots it was a sixth of the anti-ESP time.
     */
    private final Map<World, Map<Integer, List<Candidate>>> columns = new HashMap<>();
    private int columnsTick = -1;

    /** An entity read in this tick: id and horizontal position, without asking Bukkit for them for each player. */
    private static final class Candidate {
        final Entity entity;
        final int id;
        final double x;
        final double z;

        Candidate(Entity entity, int id, double x, double z) {
            this.entity = entity;
            this.id = id;
            this.x = x;
            this.z = z;
        }
    }

    /** A target of a player, with the sort key computed once (not at every comparison). */
    private static final class Slot {
        final Entity entity;
        final int id;
        /** what the player knows about it, or null if it has never checked it */
        final Track track;
        final boolean hidden;
        final long lastChecked;

        Slot(Entity entity, int id, Track track) {
            this.entity = entity;
            this.id = id;
            this.track = track;
            this.hidden = track != null && track.hidden != null;
            this.lastChecked = track == null ? 0L : track.lastCheck;
        }
    }

    /**
     * 0.12.1 (performance): everything a player knows about ONE entity, in a single object. Before, there were
     * five maps per player (hidden, last check, visible since, forced, seen in this pass) with
     * a new Integer and often a new Long at every query: in the load test with 50 bots a third of the
     * anti-ESP time. Now one lookup in an int map (IntMap) per target.
     */
    private static final class Track {
        /** non-null = hidden by us (Bukkit remembers it by UUID: the entity is needed to show it again) */
        Entity hidden;
        /** last check (0 = never) */
        long lastCheck;
        /** last instant when it was visible (0 = never) */
        long visibleSince;
        /** force-shown until (it hit you) */
        long forcedUntil;
        /** the last check pass in which it was in range */
        int seenPass;
        /** 0.12.1: send blocked until (arrived unseen: the next pass hides it) */
        long blockedUntil;
        /** a hidden player on the viewer's locator bar (null for the other entities) */
        LocatorBarDirection.Pair waypoint;
        /** that player, kept after the show for the handover */
        Player waypointOf;
    }

    /** 0.12.1: the state of a viewing player. Main thread only. */
    private static final class ViewerState {
        final dev.prisma.ac.util.IntMap<Track> tracks = new dev.prisma.ac.util.IntMap<>(64);
        /** how many entities we have hidden from them */
        int hiddenCount;
        /** check pass number (for seenPass) */
        int pass;
        /** last eye: x, y, z, tick (to predict where it will be) */
        double[] lastEye;

        Track track(int id) {
            Track t = tracks.get(id);
            if (t == null) {
                t = new Track();
                tracks.put(id, t);
            }
            return t;
        }
    }

    /** world -> blocks read in this tick */
    private final Map<World, BukkitVoxels> voxels = new HashMap<>();
    /** entity id -> x, y, z, tick, vx, vy, vz (to predict where it will be) */
    private final dev.prisma.ac.util.IntMap<double[]> motion = new dev.prisma.ac.util.IntMap<>(256);
    /** 0.12.1: viewer -> what it knows about each entity (hidden, checks, forced). Main thread only. */
    private final Map<UUID, ViewerState> viewers = new HashMap<>();
    /** TAB list removals NOT to send: "viewer:target". Read by the network thread. */
    private final Set<String> suppressTabRemove = ConcurrentHashMap.newKeySet();
    /** the hidden pairs whose server waypoint packets are dropped. Read by the network thread. */
    private final LocatorBarDirection.Filter waypoints = new LocatorBarDirection.Filter();
    /** hidden players stay on the locator bar as a direction (false: they leave it) */
    private boolean locatorBar = true;
    /** the rounding of that direction, in degrees */
    private double locatorBarStep = LocatorBarDirection.DEFAULT_STEP;

    /** the Bukkit API of the waypoints, resolved once; all null on a server without the locator bar. */
    private static final class WaypointApi {
        static final org.bukkit.attribute.Attribute TRANSMIT;
        static final org.bukkit.attribute.Attribute RECEIVE;
        static final org.bukkit.GameRule<Boolean> RULE;

        static {
            org.bukkit.attribute.Attribute transmit = null;
            org.bukkit.attribute.Attribute receive = null;
            org.bukkit.GameRule<Boolean> rule = null;
            try {
                transmit = org.bukkit.attribute.Attribute.WAYPOINT_TRANSMIT_RANGE;
                receive = org.bukkit.attribute.Attribute.WAYPOINT_RECEIVE_RANGE;
                rule = org.bukkit.GameRule.LOCATOR_BAR;
            } catch (Throwable missing) {
                transmit = null;
                receive = null;
                rule = null;
            }
            TRANSMIT = transmit;
            RECEIVE = receive;
            RULE = transmit == null || receive == null ? null : rule;
        }
    }

    // 0.12.1: decisions on arrival (PlayerTrackEntityEvent)
    private boolean hideOnTrack = true;
    private final int[] trackBudget = {0};
    /** inside one of our show() calls: the event the server fires right away is not judged */
    private boolean showing;
    private long trackBlocked;
    private long trackAllowed;

    public VisibilityService(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    public void load(FileConfiguration config) {
        this.enabled = config.getBoolean("antiEsp.enabled", true);
        this.maxDistance = config.getDouble("antiEsp.maxDistance", 64.0);
        // 0.12: new key (alwaysVisible), so the default value applies
        // even with an old config.yml that still has alwaysVisibleRadius: 8
        this.alwaysVisible = config.getDouble("antiEsp.alwaysVisible", 2.0);
        this.graceMillis = (long) (config.getDouble("antiEsp.graceSeconds", 0.7) * 1000.0);
        this.stagger = Math.max(1, config.getInt("antiEsp.stagger", 2));
        this.hidePlayers = config.getBoolean("antiEsp.entities.players", true);
        this.locatorBar = config.getBoolean("antiEsp.entities.locatorBar", true);
        this.locatorBarStep = LocatorBarDirection.step(config.getDouble("antiEsp.entities.locatorBarStep",
                LocatorBarDirection.DEFAULT_STEP));
        this.hideMobs = config.getBoolean("antiEsp.entities.mobs", true);
        this.hideItems = config.getBoolean("antiEsp.entities.items", true);
        this.hideDecorations = config.getBoolean("antiEsp.entities.decorations", true);
        this.entityDistance = config.getDouble("antiEsp.entities.maxDistance", 48.0);
        this.rayBudget = Math.max(200, config.getInt("antiEsp.rayBudget", 4000));
        this.thirdPerson = config.getBoolean("antiEsp.thirdPerson", true);
        this.hideOnTrack = config.getBoolean("antiEsp.hideOnTrack", true);
        this.farDistance = Math.max(16.0, config.getDouble("antiEsp.farDistance", 40.0));
        this.farIntervalMs = Math.max(50L, config.getLong("antiEsp.farIntervalMs", 400L));
        loadTrackingRanges();
        if (!enabled) {
            showAll();
        }
    }

    // =====================================================================
    //  0.12: how far the server sends entities
    // =====================================================================

    /** The tracking distances from spigot.yml (world-settings.default.entity-tracking-range). */
    private void loadTrackingRanges() {
        trackingRanges.clear();
        worldRanges.clear();
        typeRanges.clear();
        spigotConfig = null;
        // the default values of Paper 1.20.5+
        trackingRanges.put("players", 128);
        trackingRanges.put("animals", 96);
        trackingRanges.put("monsters", 96);
        trackingRanges.put("misc", 96);
        trackingRanges.put("display", 128);
        trackingRanges.put("other", 64);
        try {
            org.bukkit.configuration.file.YamlConfiguration spigot = org.bukkit.Bukkit.spigot().getSpigotConfig();
            if (spigot == null) {
                return;
            }
            spigotConfig = spigot;
            for (String key : new ArrayList<>(trackingRanges.keySet())) {
                int v = spigot.getInt("world-settings.default.entity-tracking-range." + key, -1);
                if (v > 0) {
                    trackingRanges.put(key, v);
                }
            }
        } catch (Throwable ignored) {
            // without spigot.yml (bench, odd forks): the default values
        }
    }

    /**
     * 0.12.1: the tracking distances of a world. As the server does,
     * world-settings.&lt;world&gt; wins over world-settings.default: before, only
     * default was read, and a world with larger distances sent
     * entities beyond the anti-ESP range.
     */
    private Map<String, Integer> rangesFor(World world) {
        if (world == null || spigotConfig == null) {
            return trackingRanges;
        }
        return worldRanges.computeIfAbsent(world.getName(), name -> {
            Map<String, Integer> m = new HashMap<>(trackingRanges);
            try {
                for (String key : trackingRanges.keySet()) {
                    int v = spigotConfig.getInt("world-settings." + name + ".entity-tracking-range." + key, -1);
                    if (v > 0) {
                        m.put(key, v);
                    }
                }
            } catch (Throwable ignored) {
                // we stay with the default ones
            }
            return m;
        });
    }

    /** 0.12.1: the player tracking distance from spigot.yml (the test bot uses it). */
    public int playerTrackingRange() {
        return trackingRanges.getOrDefault("players", 128);
    }

    /** The per-type distances of a world (0.12.1: looked up once per check, not per entity). */
    private java.util.EnumMap<org.bukkit.entity.EntityType, Integer> typeRangesOf(World world) {
        return typeRanges.computeIfAbsent(world.getName(),
                k -> new java.util.EnumMap<>(org.bukkit.entity.EntityType.class));
    }

    /** The spigot.yml tracking distance for this entity (0.12.1: once per world and type). */
    private int trackingRangeFor(Entity e) {
        return trackingRangeFor(e, typeRangesOf(e.getWorld()));
    }

    private int trackingRangeFor(Entity e, java.util.EnumMap<org.bukkit.entity.EntityType, Integer> m) {
        org.bukkit.entity.EntityType type = e.getType();
        Integer v = m.get(type);
        if (v == null) {
            v = computeTrackingRange(e);
            m.put(type, v);
        }
        return v;
    }

    /** The spigot.yml category for the tracking distance. */
    private int computeTrackingRange(Entity e) {
        String key;
        if (e instanceof Player) {
            key = "players";
        } else if (e instanceof org.bukkit.entity.Monster || e instanceof org.bukkit.entity.Slime
                || e instanceof org.bukkit.entity.Ghast || e instanceof org.bukkit.entity.Phantom
                || e instanceof org.bukkit.entity.Raider) {
            key = "monsters";
        } else if (e instanceof org.bukkit.entity.Animals || e instanceof org.bukkit.entity.Ambient
                || e instanceof org.bukkit.entity.WaterMob || e instanceof org.bukkit.entity.Villager
                || e instanceof org.bukkit.entity.Golem || e instanceof org.bukkit.entity.Allay) {
            key = "animals";
        } else if (e instanceof Item || e instanceof ArmorStand || e instanceof Hanging || e instanceof Projectile
                || e instanceof org.bukkit.entity.ExperienceOrb) {
            key = "misc";
        } else if (e instanceof org.bukkit.entity.Display) {
            key = "display";
        } else {
            key = "other";
        }
        Integer v = rangesFor(e.getWorld()).get(key);
        return v == null ? 96 : v;
    }

    /**
     * The tracker never sends beyond the view distance times 16
     * blocks (Paper and Spigot: {@code Math.min(range, viewDistance * 16)}).
     * 0.12.1: before, (distance - 1) chunks, one chunk less than the server:
     * players between 112 and 128 blocks (distance 8) arrived without a check.
     */
    private double viewCap(Player viewer) {
        int chunks;
        try {
            chunks = viewer.getViewDistance();
        } catch (Throwable ignored) {
            chunks = viewer.getWorld().getViewDistance();
        }
        return Math.max(32.0, chunks * 16.0);
    }

    /**
     * 0.12.1: the distance the server tracker looks at, ONLY
     * horizontally (x and z): Paper and Spigot send an entity at any
     * height, as long as it is close enough horizontally. Before, the anti-ESP
     * used the 3D distance: a mob 90 blocks farther away and 60 farther
     * down (in a cave) was at 108, "out of range", and was not hidden,
     * but the server sent it anyway (90 &lt; 96) and the ESP drew it.
     */
    public static double trackedDistance(double viewerX, double viewerZ, double targetX, double targetZ) {
        return Math.hypot(viewerX - targetX, viewerZ - targetZ);
    }

    /**
     * 0.12.1: where to look for the entities to check: the square of side
     * 2r horizontally, over the WHOLE height of the world. Before, a cube of side 2r
     * around the eyes: from the surface (y 80) the mobs in the deep caves
     * (y -50) were below the cube, so they were not checked and
     * were shown again.
     */
    public static BoundingBox trackingBox(double x, double z, double r, double minY, double maxY) {
        return new BoundingBox(x - r, minY, z - r, x + r, maxY, z + r);
    }

    /**
     * How far this target is hidden: the tracking distance
     * of its category (capped by the view distance), never
     * less than maxDistance / entities.maxDistance from the config.
     */
    private double range(Player viewer, Entity target) {
        return range(viewCap(viewer), target);
    }

    /** 0.12.1: with the view-distance cap already computed (once per player). */
    private double range(double viewCap, Entity target) {
        return range(viewCap, target, typeRangesOf(target.getWorld()));
    }

    private double range(double viewCap, Entity target,
                         java.util.EnumMap<org.bukkit.entity.EntityType, Integer> types) {
        double configured = target instanceof Player ? maxDistance : entityDistance;
        double tracking = Math.min(trackingRangeFor(target, types), viewCap);
        return Math.max(configured, tracking + 2.0);
    }

    /** 0.12.1: the world's entities to check, per chunk column (one read per world and tick). */
    private Map<Integer, List<Candidate>> columnsOf(World world) {
        if (columnsTick != tickCounter) {
            columns.clear();
            columnsTick = tickCounter;
        }
        Map<Integer, List<Candidate>> m = columns.get(world);
        if (m != null) {
            return m;
        }
        m = new HashMap<>();
        Location tmp = new Location(world, 0, 0, 0);
        for (Entity e : world.getEntities()) {
            if (e instanceof Player || !category(e)) {
                continue;
            }
            e.getLocation(tmp);
            int key = columnKey(Location.locToBlock(tmp.getX()) >> 4, Location.locToBlock(tmp.getZ()) >> 4);
            m.computeIfAbsent(key, k -> new ArrayList<>()).add(new Candidate(e, e.getEntityId(), tmp.getX(), tmp.getZ()));
        }
        columns.put(world, m);
        return m;
    }

    /**
     * The chunk column as an int: a well-distributed hash (a Long {@code cx << 32 | cz} has hash {@code cx ^ cz},
     * and diagonal columns ended up in the same bucket). Two columns 65536 chunks apart have the
     * same key: the extra entities are discarded by the distance check.
     */
    private static int columnKey(int cx, int cz) {
        return (cx << 16) ^ (cz & 0xFFFF);
    }

    /** The radius (horizontal) in which to look for the entities to check. */
    private double searchRange(Player viewer) {
        int max = 0;
        for (int v : rangesFor(viewer.getWorld()).values()) {
            max = Math.max(max, v);
        }
        return Math.max(Math.max(maxDistance, entityDistance), Math.min(max, viewCap(viewer)) + 2.0);
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** Network thread: is this TAB removal ours and must not be sent? (consumes it) */
    public boolean consumeTabRemove(UUID viewer, UUID target) {
        return suppressTabRemove.remove(viewer + ":" + target);
    }

    // =====================================================================
    //  every tick (main thread)
    // =====================================================================

    public void tick() {
        if (!enabled) {
            return;
        }
        tickCounter++;
        if (tickCounter % 200 == 0) {
            cleanup();
        }
        for (BukkitVoxels v : voxels.values()) {
            v.clear();
        }
        // 0.12.1: a quarter of the budget for the entities arriving in this tick (PlayerTrackEntityEvent)
        trackBudget[0] = Math.max(400, rayBudget * VOXELS_PER_RAY / 4);
        decideHeldSpawns();
        List<Player> players = new ArrayList<>(plugin.getServer().getOnlinePlayers());
        List<Player> due = new ArrayList<>();
        for (int i = 0; i < players.size(); i++) {
            if (i % stagger == tickCounter % stagger) {
                due.add(players.get(i));
            }
        }
        if (due.isEmpty()) {
            return;
        }
        // the budget (in blocks traversed) split among those whose turn it is now:
        // someone with a mob farm in front of them does not leave the others without checks
        int share = Math.max(400, rayBudget * VOXELS_PER_RAY / due.size());
        for (Player viewer : due) {
            if (viewer.getGameMode() == GameMode.SPECTATOR || viewer.hasPermission("prisma.esp.bypass")) {
                showEverything(viewer);
                continue;
            }
            evaluate(viewer, players, new int[]{share});
            updateWaypoints(viewer);
        }
    }

    private void evaluate(Player viewer, List<Player> players, int[] budget) {
        World world = viewer.getWorld();
        BukkitVoxels w = voxels.get(world);
        if (w == null || w.getWorld() != world) {
            w = new BukkitVoxels(world); // new world (or reloaded with the same UID)
            voxels.put(world, w);
        }
        Location eye = viewer.getEyeLocation();
        double[] eyeNow = {eye.getX(), eye.getY(), eye.getZ()};
        ViewerState st = state(viewer.getUniqueId());
        double[] predicted = predictEye(w, st, eyeNow);
        Vector dir = eye.getDirection();
        double[] look = {dir.getX(), dir.getY(), dir.getZ()};
        double[][] views = SightModel.viewpoints(w, eyeNow, predicted, look, thirdPerson);
        // 0.12: for far targets only eyes and predicted eyes
        double[][] coarseViews = SightModel.viewpoints(w, eyeNow, predicted, look, false);

        // who to check: first the hidden ones (if they become visible again it must
        // be immediate), then the visible ones (hiding them can wait)
        int pass = ++st.pass;
        List<Slot> targets = new ArrayList<>();
        // 0.12.1 (performance): a far target (horizontally beyond
        // farDistance, hence far in 3D too) checked less than
        // farIntervalMs ago does not even enter the list: update would skip it
        // anyway, but after position, maps and sorting. With 50 players
        // it was three quarters of the targets of every check.
        long now = dev.prisma.ac.util.Clock.millis();
        double farSq = farDistance * farDistance;
        double ex = eye.getX();
        double ez = eye.getZ();
        if (hidePlayers) {
            Location tmp = new Location(world, 0, 0, 0);
            for (Player target : players) {
                if (target == viewer) {
                    continue;
                }
                if (target.getWorld() == world) {
                    int id = target.getEntityId();
                    Track t = st.tracks.get(id);
                    long last = t == null ? 0L : t.lastCheck;
                    if (last != 0L && now - last < farIntervalMs) {
                        target.getLocation(tmp);
                        double dx = tmp.getX() - ex;
                        double dz = tmp.getZ() - ez;
                        if (dx * dx + dz * dz > farSq) {
                            continue;
                        }
                    }
                    targets.add(new Slot(target, id, t));
                } else {
                    // in another world, our direction leaves the locator bar
                    show(viewer, st, st.tracks.get(target.getEntityId()), target, true);
                }
            }
        }
        if (hideMobs || hideItems || hideDecorations) {
            // 0.12: up to the server's tracking distance, no longer 48;
            // 0.12.1: horizontally, at any height (like the tracker), from the
            // chunk columns read once per tick (columnsOf)
            double r = searchRange(viewer);
            Map<Integer, List<Candidate>> cols = columnsOf(world);
            int x0 = Location.locToBlock(ex - r) >> 4;
            int x1 = Location.locToBlock(ex + r) >> 4;
            int z0 = Location.locToBlock(ez - r) >> 4;
            int z1 = Location.locToBlock(ez + r) >> 4;
            for (int cx = x0; cx <= x1; cx++) {
                for (int cz = z0; cz <= z1; cz++) {
                    List<Candidate> list = cols.get(columnKey(cx, cz));
                    if (list == null) {
                        continue;
                    }
                    for (Candidate c : list) {
                        double dx = c.x - ex;
                        double dz = c.z - ez;
                        if (Math.abs(dx) > r || Math.abs(dz) > r) {
                            continue;
                        }
                        Track t = st.tracks.get(c.id);
                        long last = 0L;
                        if (t != null) {
                            t.seenPass = pass; // in range: if it is hidden, it stays ours
                            last = t.lastCheck;
                        }
                        if (last != 0L && now - last < farIntervalMs && dx * dx + dz * dz > farSq) {
                            continue; // far away and checked recently
                        }
                        targets.add(new Slot(c.entity, c.id, t));
                    }
                }
            }
        }
        // hidden first, then visible; within each, first those not
        // checked for the longest time: with many mobs and little budget nobody stays
        // at the back of the queue (0.12: before, the visible ones stayed in the
        // world's order, and the far ones at the end were never hidden). 0.12.1: the
        // key is computed once per target, not at every comparison.
        targets.sort((a, b) -> a.hidden != b.hidden ? (a.hidden ? -1 : 1) : Long.compare(a.lastChecked, b.lastChecked));
        double cap = viewCap(viewer);
        java.util.EnumMap<org.bukkit.entity.EntityType, Integer> types = typeRangesOf(world);
        for (Slot s : targets) {
            update(viewer, st, s, w, eye, views, coarseViews, range(cap, s.entity, types), budget, now);
        }
        // hidden by us and out of range (or dead, or in another world)
        if (st.hiddenCount > 0) {
            List<Track> gone = new ArrayList<>();
            st.tracks.forEachValue(t -> {
                if (t.hidden != null && !(t.hidden instanceof Player) && t.seenPass != pass) {
                    gone.add(t);
                }
            });
            for (Track t : gone) {
                show(viewer, st, t, t.hidden); // even if dead or unloaded: Bukkit remembers it by UUID
            }
        }
    }

    /** The state of a viewing player (created on first use). */
    private ViewerState state(UUID viewer) {
        ViewerState st = viewers.get(viewer);
        if (st == null) {
            st = new ViewerState();
            viewers.put(viewer, st);
        }
        return st;
    }

    /**
     * Where the eyes will be a few ticks from now (whoever turns the corner), or null if
     * standing still: never inside or beyond a block (whoever runs into a wall or jumps
     * under a ceiling does not see the other side).
     */
    private double[] predictEye(SightModel.Voxels w, ViewerState st, double[] eye) {
        double[] prev = st.lastEye;
        st.lastEye = new double[]{eye[0], eye[1], eye[2], tickCounter};
        if (prev == null) {
            return null;
        }
        return SightModel.predict(w, eye, prev, tickCounter - prev[3], stagger + 3, 1.5);
    }

    /** Per-tick velocity of an entity (from its positions), updated once per tick. */
    private double[] velocity(Entity target) {
        Location l = target.getLocation();
        int id = target.getEntityId();
        double[] m = motion.get(id);
        if (m != null && m[3] == tickCounter) {
            return m;
        }
        double[] next = {l.getX(), l.getY(), l.getZ(), tickCounter, 0, 0, 0};
        if (m == null && !(target instanceof Player)) {
            // first check: for mobs the server already knows the velocity
            Vector v = target.getVelocity();
            next[4] = v.getX();
            next[5] = v.getY();
            next[6] = v.getZ();
        } else if (m != null) {
            double ticks = tickCounter - m[3];
            if (ticks > 0 && ticks <= 20) {
                next[4] = (l.getX() - m[0]) / ticks;
                next[5] = (l.getY() - m[1]) / ticks;
                next[6] = (l.getZ() - m[2]) / ticks;
                if (next[4] * next[4] + next[5] * next[5] + next[6] * next[6] > 16.0) {
                    next[4] = next[5] = next[6] = 0; // teleport
                }
            }
        }
        motion.put(id, next);
        return next;
    }

    private boolean category(Entity e) {
        if (e instanceof Item) {
            return hideItems;
        }
        if (e instanceof ArmorStand || e instanceof Hanging) {
            return hideDecorations;
        }
        if (e instanceof LivingEntity) {
            if (!hideMobs) {
                return false;
            }
            String type = e.getType().name();
            // bosses and giants: too big for the point-based line of sight
            return !(type.equals("ENDER_DRAGON") || type.equals("WITHER") || type.equals("GHAST")
                    || type.equals("HAPPY_GHAST") || type.equals("GIANT") || type.equals("WARDEN"));
        }
        return false;
    }

    private void update(Player viewer, ViewerState st, Slot slot, BukkitVoxels w, Location eye, double[][] views,
                        double[][] coarseViews, double range, int[] budget, long now) {
        Entity target = slot.entity;
        Track t = slot.track;
        Location loc = target.getLocation();
        double distance = loc.distance(eye);
        if (trackedDistance(eye.getX(), eye.getZ(), loc.getX(), loc.getZ()) > range) {
            // out of range nothing is hidden (the server's tracking distance
            // takes care of it, and it is horizontal: 0.12.1):
            // if it was hidden by us, it is shown again
            show(viewer, st, t, target);
            return;
        }
        boolean far = distance > farDistance;
        long last = t == null ? 0L : t.lastCheck;
        if (far && last != 0L && now - last < farIntervalMs) {
            // 0.12: far ones are rechecked every farIntervalMs. 0.12.1:
            // before mustShow (glowing, name, vehicle...): it was the most
            // expensive part for each player's dozens of far mobs
            return;
        }
        boolean shouldSee;
        if (distance <= alwaysVisible || mustShow(viewer, target, now, t)) {
            shouldSee = true;
        } else {
            int result = budget[0] <= 0 ? SightModel.NO_BUDGET
                    : lineOfSight(w, far ? coarseViews : views, target, budget, far);
            if (result == SightModel.NO_BUDGET) {
                // Budget exhausted: nothing changes, except whoever has been hidden too long
                // without a check (could be visible): shown again.
                // 0.12.1: only if close; far away it stays hidden until its turn.
                long starve = far ? STARVE_FAR_MILLIS : STARVE_MILLIS;
                if (t != null && t.hidden != null && distance <= STARVE_SHOW_DISTANCE
                        && (last == 0L || now - last > starve)) {
                    t.visibleSince = now;
                    show(viewer, st, t, target);
                }
                return;
            }
            shouldSee = result == SightModel.VISIBLE;
        }
        if (t == null) {
            t = st.track(slot.id);
        }
        t.lastCheck = now;
        if (shouldSee) {
            t.visibleSince = now;
            t.blockedUntil = 0L; // arrival blocked but now visible: the server sends it on the next attempt
            show(viewer, st, t, target);
            return;
        }
        if (t.visibleSince != 0L && now - t.visibleSince < graceMillis) {
            return;
        }
        hide(viewer, st, t, target);
    }

    /** For diagnostics: the same, with the Track looked up here. */
    private boolean mustShow(Player viewer, Entity target, long now) {
        ViewerState st = viewers.get(viewer.getUniqueId());
        return mustShow(viewer, target, now, st == null ? null : st.tracks.get(target.getEntityId()));
    }

    private boolean mustShow(Player viewer, Entity target, long now, Track track) {
        if (target.isGlowing()) {
            return true; // Glowing is visible through walls in vanilla too
        }
        if (!(target instanceof Player) && target.isCustomNameVisible() && target.getCustomName() != null) {
            return true; // always-visible names (holograms, named mobs) are visible through walls in vanilla
        }
        if (target instanceof ArmorStand && ((ArmorStand) target).isMarker()) {
            return true; // marker: no box, usually holograms and decorations
        }
        // the vehicle and the passengers (0.12.1: without getPassengers, which copies the list:
        // "viewer among the passengers of target" is viewer.getVehicle() == target)
        if (viewer.getVehicle() == target || target.getVehicle() == viewer) {
            return true;
        }
        if (target instanceof LivingEntity && ((LivingEntity) target).isLeashed()) {
            try {
                if (((LivingEntity) target).getLeashHolder() == viewer) {
                    return true;
                }
            } catch (IllegalStateException ignored) {
                // not leashed
            }
        }
        // 0.12.1: isTamed first (getOwner also searches offline players), and getOwner only once
        org.bukkit.entity.AnimalTamer owner = target instanceof Tameable && ((Tameable) target).isTamed()
                ? ((Tameable) target).getOwner() : null;
        if (owner != null && viewer.getUniqueId().equals(owner.getUniqueId())) {
            return true;
        }
        return track != null && now < track.forcedUntil;
    }

    // =====================================================================
    //  diagnostics: /prisma esp <player> (0.12)
    // =====================================================================

    /**
     * What the anti-ESP decides right now for the entities near {@code viewer}:
     * distance, height difference, state (hidden or shown) and the
     * line of sight recomputed with an unlimited budget. Main thread.
     */
    public List<String> diagnose(Player viewer, int max) {
        List<String> out = new ArrayList<>();
        out.add("&7anti-ESP " + (enabled ? dev.prisma.ac.gui.Lang.t("&aacceso", "&aon") : dev.prisma.ac.gui.Lang.t("&cSPENTO", "&cOFF")) + dev.prisma.ac.gui.Lang.t("&7, sempre visibile entro &f", "&7, always visible within &f") + alwaysVisible
                + dev.prisma.ac.gui.Lang.t("&7 blocchi, mob &f", "&7 blocks, mobs &f") + hideMobs + dev.prisma.ac.gui.Lang.t("&7, giocatori &f", "&7, players &f") + hidePlayers + dev.prisma.ac.gui.Lang.t("&7, terza persona &f", "&7, third person &f") + thirdPerson
                + "&7, budget &f" + rayBudget * VOXELS_PER_RAY + dev.prisma.ac.gui.Lang.t("&7 blocchi/tick", "&7 blocks/tick"));
        out.add(dev.prisma.ac.gui.Lang.t("&7arrivi (Paper): ", "&7arrivals (Paper): ") + (dev.prisma.ac.compat.Compat.PAPER_TRACK_EVENT && hideOnTrack
                ? "&f" + trackBlocked + dev.prisma.ac.gui.Lang.t("&7 bloccati (non visti), &f", "&7 blocked (not seen), &f") + trackAllowed + dev.prisma.ac.gui.Lang.t("&7 lasciati passare", "&7 let through")
                : dev.prisma.ac.gui.Lang.t("&8non attivo (", "&8inactive (") + (hideOnTrack ? dev.prisma.ac.gui.Lang.t("serve Paper", "needs Paper") : "hideOnTrack: false") + ")"));
        out.add("&7locator bar: " + (WaypointApi.RULE == null
                ? dev.prisma.ac.gui.Lang.t("&8non c'e' su questo server", "&8not on this server")
                : !locatorBar
                ? dev.prisma.ac.gui.Lang.t("&7chi e' nascosto ne esce (locatorBar: false)", "&7hidden players leave it (locatorBar: false)")
                : dev.prisma.ac.gui.Lang.t("&7chi e' nascosto resta come direzione, a passi di &f", "&7hidden players stay as a direction, in steps of &f")
                + locatorBarStep + dev.prisma.ac.gui.Lang.t("&7 gradi", "&7 degrees"))
                + dev.prisma.ac.gui.Lang.t("&7, coppie nascoste &f", "&7, hidden pairs &f") + waypoints.hiddenPairs());
        out.add(dev.prisma.ac.gui.Lang.t("&7raggio (in pianta, a ogni quota): tracciamento del server &f", "&7range (horizontal, at any height): server tracking &f") + rangesFor(viewer.getWorld())
                + dev.prisma.ac.gui.Lang.t("&7, taglio della distanza di visualizzazione &f", "&7, view-distance cap &f")
                + Math.round(viewCap(viewer)) + dev.prisma.ac.gui.Lang.t("&7, lontani da &f", "&7, far beyond &f") + farDistance + dev.prisma.ac.gui.Lang.t("&7 (ogni ", "&7 (every ") + farIntervalMs + " ms)");
        if (viewer.getGameMode() == GameMode.SPECTATOR || viewer.hasPermission("prisma.esp.bypass")) {
            out.add("&c" + viewer.getName() + dev.prisma.ac.gui.Lang.t(" e' spettatore o ha prisma.esp.bypass: vede tutto", " is a spectator or has prisma.esp.bypass: sees everything"));
        }
        World world = viewer.getWorld();
        BukkitVoxels w = new BukkitVoxels(world);
        Location eye = viewer.getEyeLocation();
        double[] eyeNow = {eye.getX(), eye.getY(), eye.getZ()};
        ViewerState vst = viewers.get(viewer.getUniqueId());
        double[] prev = vst == null ? null : vst.lastEye;
        double[] predicted = prev == null ? null
                : SightModel.predict(w, eyeNow, prev, Math.max(1.0, tickCounter - prev[3]), stagger + 3, 1.5);
        Vector dir = eye.getDirection();
        double[][] views = SightModel.viewpoints(w, eyeNow, predicted,
                new double[]{dir.getX(), dir.getY(), dir.getZ()}, thirdPerson);
        double[][] coarseViews = SightModel.viewpoints(w, eyeNow, predicted,
                new double[]{dir.getX(), dir.getY(), dir.getZ()}, false);
        out.add(dev.prisma.ac.gui.Lang.t("&7occhi a y=&f", "&7eyes at y=&f") + Math.round(eye.getY() * 10.0) / 10.0 + dev.prisma.ac.gui.Lang.t("&7, punti di vista: &f", "&7, viewpoints: &f") + views.length
                + dev.prisma.ac.gui.Lang.t("&7, nascoste da noi: &f", "&7, hidden by us: &f") + (vst == null ? 0 : vst.hiddenCount));
        List<Entity> targets = new ArrayList<>();
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            if (p != viewer && p.getWorld() == world) {
                targets.add(p);
            }
        }
        double r = searchRange(viewer);
        for (Entity e : world.getNearbyEntities(trackingBox(eye.getX(), eye.getZ(), r,
                world.getMinHeight(), world.getMaxHeight()))) {
            if (!(e instanceof Player) && category(e)) {
                targets.add(e);
            }
        }
        targets.sort(java.util.Comparator.comparingDouble(e -> e.getLocation().distanceSquared(eye)));
        long now = dev.prisma.ac.util.Clock.millis();
        int shown = 0;
        for (Entity target : targets) {
            if (shown++ >= max) {
                out.add(dev.prisma.ac.gui.Lang.t("&8... altre ", "&8... more: ") + (targets.size() - max));
                break;
            }
            double distance = target.getLocation().distance(eye);
            double flat = trackedDistance(eye.getX(), eye.getZ(), target.getLocation().getX(),
                    target.getLocation().getZ());
            double dy = target.getLocation().getY() - viewer.getLocation().getY();
            Track tr = vst == null ? null : vst.tracks.get(target.getEntityId());
            boolean ours = tr != null && tr.hidden != null;
            String reason;
            double range = range(viewer, target);
            if (target instanceof Player && !hidePlayers) {
                // players are listed even when the config does not hide them: say so, not the line of sight
                reason = dev.prisma.ac.gui.Lang.t("categoria non nascosta (antiEsp.entities.players: false)",
                        "category not hidden (antiEsp.entities.players: false)");
            } else if (flat > range) {
                reason = dev.prisma.ac.gui.Lang.t("fuori raggio (", "out of range (") + Math.round(range) + dev.prisma.ac.gui.Lang.t(" in pianta: il server non la manda)", " horizontal: the server does not send it)");
            } else if (distance <= alwaysVisible) {
                reason = dev.prisma.ac.gui.Lang.t("entro il raggio sempre visibile", "within the always-visible radius");
            } else if (mustShow(viewer, target, now)) {
                reason = dev.prisma.ac.gui.Lang.t("sempre mostrata (glowing, nome, mezzo, tuo animale, ti ha colpito)", "always shown (glowing, name tag, vehicle, your pet, hit you)");
            } else {
                boolean far = distance > farDistance;
                int[] budget = {Integer.MAX_VALUE / 2};
                int res = lineOfSight(w, far ? coarseViews : views, target, budget, far);
                int used = Integer.MAX_VALUE / 2 - budget[0];
                reason = dev.prisma.ac.gui.Lang.t("linea di vista", "line of sight") + (far ? dev.prisma.ac.gui.Lang.t(" (lontana)", " (far)") : "") + ": "
                        + (res == SightModel.VISIBLE ? dev.prisma.ac.gui.Lang.t("&aVISIBILE", "&aVISIBLE") : dev.prisma.ac.gui.Lang.t("&cNASCOSTA", "&cHIDDEN")) + " &7(" + used + dev.prisma.ac.gui.Lang.t(" blocchi attraversati)", " blocks crossed)");
            }
            out.add((ours ? dev.prisma.ac.gui.Lang.t("&c[nascosta] ", "&c[hidden] ") : dev.prisma.ac.gui.Lang.t("&a[mostrata] ", "&a[shown] ")) + "&f" + target.getType().name().toLowerCase()
                    + " &8#" + target.getEntityId() + " &7d=&f" + Math.round(distance * 10.0) / 10.0
                    + dev.prisma.ac.gui.Lang.t(" &7pianta=&f", " &7flat=&f") + Math.round(flat * 10.0) / 10.0
                    + " &7dy=&f" + (dy >= 0 ? "+" : "") + Math.round(dy * 10.0) / 10.0
                    + " &7canSee=&f" + viewer.canSee(target)
                    + (ours && tr.waypoint != null ? dev.prisma.ac.gui.Lang.t(" &7barra=&f", " &7bar=&f")
                    + (tr.waypoint.sent() ? dev.prisma.ac.gui.Lang.t("direzione", "direction") : "-") : "")
                    + " &7-> " + reason);
        }
        if (targets.isEmpty()) {
            out.add(dev.prisma.ac.gui.Lang.t("&7nessuna entita' entro ", "&7no entities within ") + entityDistance + dev.prisma.ac.gui.Lang.t(" blocchi", " blocks"));
        }
        return out;
    }

    // =====================================================================
    //  line of sight
    // =====================================================================

    /**
     * Could the target be seen? Its box, enlarged by
     * {@link #MARGIN} and moved to where it will be a few ticks from now, from all the
     * viewpoints (eyes, future eyes, F5 cameras).
     */
    private int lineOfSight(BukkitVoxels w, double[][] views, Entity target, int[] budget) {
        return lineOfSight(w, views, target, budget, false);
    }

    /** @param coarse 0.12: far target, fewer points (see SightModel.points) */
    private int lineOfSight(BukkitVoxels w, double[][] views, Entity target, int[] budget, boolean coarse) {
        // Vehicle and passengers are a single thing: a hidden horse with the
        // rider's head visible above the wall would make the rider
        // float. The box of the whole group is looked at.
        Entity root = target;
        for (int i = 0; i < 4 && root.getVehicle() != null; i++) {
            root = root.getVehicle();
        }
        BoundingBox b = root.getBoundingBox().clone();
        addPassengers(b, root, 0);
        double[] v = velocity(root);
        double[] real = {b.getMinX(), b.getMinY(), b.getMinZ(), b.getMaxX(), b.getMaxY(), b.getMaxZ()};
        double[] box = SightModel.expand(real[0], real[1], real[2], real[3], real[4], real[5],
                v[4], v[5], v[6], stagger + 3, MAX_SHIFT, MARGIN);
        return SightModel.visible(w, views, SightModel.points(real, box, coarse), budget);
    }

    private static void addPassengers(BoundingBox box, Entity vehicle, int depth) {
        if (depth > 3) {
            return;
        }
        for (Entity passenger : vehicle.getPassengers()) {
            box.union(passenger.getBoundingBox());
            addPassengers(box, passenger, depth + 1);
        }
    }

    // =====================================================================
    //  hide / show
    // =====================================================================

    /**
     * v9.1: a vanished staffer, for non-staff players, is handled ONLY by
     * vanish. Vanish and anti-ESP use the same plugin for hidePlayer: if
     * the anti-ESP had hidden them (wall) and then shown them again (line of sight),
     * it would make them reappear in full vanish.
     */
    private boolean vanishedFor(Player viewer, Entity target) {
        return target instanceof Player && plugin.getVanish() != null
                && plugin.getVanish().isHiddenFrom(viewer, (Player) target);
    }

    private void hide(Player viewer, ViewerState st, Track t, Entity target) {
        if (t.hidden != null || vanishedFor(viewer, target)) {
            return;
        }
        if (target instanceof Player) {
            Player player = (Player) target;
            if (!viewer.canSee(player)) {
                return; // already hidden by another plugin (vanish): we don't touch it
            }
            LocatorBarDirection.Client client = pairClient(viewer, player);
            if (WaypointApi.RULE == null) {
                client.hideEntity();
            } else {
                // on the locator bar the hidden player becomes a direction (or nothing), never a block
                if (t.waypoint == null) {
                    t.waypoint = new LocatorBarDirection.Pair();
                }
                t.waypointOf = player;
                Location from = player.getLocation();
                Location to = viewer.getLocation();
                LocatorBarDirection.hide(waypoints, t.waypoint, viewer.getUniqueId(), player.getUniqueId(), client,
                        waypointShows(viewer, player, from, to),
                        LocatorBarDirection.azimuth(from.getX(), from.getZ(), to.getX(), to.getZ()), locatorBarStep);
            }
        } else {
            if (!viewer.canSee(target)) {
                return;
            }
            viewer.hideEntity(plugin, target);
        }
        t.hidden = target;
        st.hiddenCount++;
    }

    /** Shows it again (if we hid it). For callers that don't have the player's state at hand. */
    private void show(Player viewer, Entity target) {
        ViewerState st = viewers.get(viewer.getUniqueId());
        if (st != null) {
            show(viewer, st, st.tracks.get(target.getEntityId()), target);
        }
    }

    private void show(Player viewer, ViewerState st, Track t, Entity target) {
        show(viewer, st, t, target, false);
    }

    /**
     * @param untrack our direction leaves the locator bar (the player is in another world) instead of
     *                waiting for the server's next waypoint to replace it
     */
    private void show(Player viewer, ViewerState st, Track t, Entity target, boolean untrack) {
        if (t == null || t.hidden == null) {
            return;
        }
        t.hidden = null;
        t.blockedUntil = 0L;
        st.hiddenCount--;
        boolean vanished = vanishedFor(viewer, target);
        if (t.waypoint != null && target instanceof Player) {
            // before the server shows them again; a vanished player's direction leaves too
            releaseWaypoint(viewer, t, (Player) target, untrack || vanished);
        }
        if (vanished) {
            return; // in the meantime it went into vanish: it stays hidden
        }
        // 0.12.1: show immediately starts the server tracker (PlayerTrackEntityEvent): it must not be re-judged
        showing = true;
        try {
            if (target instanceof Player) {
                viewer.showPlayer(plugin, (Player) target);
                fixTab(viewer, (Player) target);
            } else {
                viewer.showEntity(plugin, target); // even if not valid: clears the "hidden" state by UUID
            }
        } finally {
            showing = false;
        }
    }

    // =====================================================================
    //  a hidden player on the locator bar, as a direction only
    // =====================================================================

    @Override
    public LocatorBarDirection.Filter waypoints() {
        return waypoints;
    }

    /** hidePlayer (the TAB entry kept) and our waypoint packets, for one pair. */
    private LocatorBarDirection.Client pairClient(Player viewer, Player target) {
        return new LocatorBarDirection.Client() {
            @Override
            public void hideEntity() {
                // the TAB list entry stays: the removal the server is about to send must be discarded
                suppressTabRemove.add(viewer.getUniqueId() + ":" + target.getUniqueId());
                viewer.hidePlayer(plugin, target);
            }

            @Override
            public void send(LocatorBarDirection.Op op, float angle) {
                sendWaypoint(viewer, target.getUniqueId(), op, angle);
            }
        };
    }

    /** The pair ends: our direction removed ({@code untrack}) or left for the server's next waypoint. */
    private void releaseWaypoint(Player viewer, Track t, Player target, boolean untrack) {
        LocatorBarDirection.release(waypoints, t.waypoint, viewer.getUniqueId(), target.getUniqueId(),
                pairClient(viewer, target), untrack);
    }

    /**
     * Vanilla's rules for {@code target}'s waypoint on {@code viewer}'s locator bar, without the server's canSee
     * (the hiding itself): the gamerule, spectators, passengers, the transmit range (crouching, invisibility, a
     * carved pumpkin or a mob head bring it to 0) and the receive range. Never for a vanished, dead or absent player.
     */
    private boolean waypointShows(Player viewer, Player target, Location from, Location to) {
        if (!locatorBar || WaypointApi.RULE == null || !target.isOnline() || target.isDead() || viewer.isDead()
                || from.getWorld() != to.getWorld() || vanishedFor(viewer, target)) {
            return false;
        }
        Boolean rule = to.getWorld().getGameRuleValue(WaypointApi.RULE);
        org.bukkit.attribute.AttributeInstance transmit = target.getAttribute(WaypointApi.TRANSMIT);
        org.bukkit.attribute.AttributeInstance receive = viewer.getAttribute(WaypointApi.RECEIVE);
        return LocatorBarDirection.shows(!Boolean.FALSE.equals(rule), target.getGameMode() == GameMode.SPECTATOR,
                rides(viewer, target), transmit == null ? 0.0 : transmit.getValue(),
                receive == null ? 0.0 : receive.getValue(), from.distance(to));
    }

    /** The viewer rides the target, directly or on top of other passengers. */
    private static boolean rides(Player viewer, Player target) {
        Entity vehicle = viewer.getVehicle();
        for (int i = 0; i < 8 && vehicle != null; i++) {
            if (vehicle == target) {
                return true;
            }
            vehicle = vehicle.getVehicle();
        }
        return false;
    }

    /**
     * On the viewer's turn: the direction of every player hidden from them, sent when it moves past the step (an
     * angle and two attributes per pair, no rays). Main thread.
     */
    private void updateWaypoints(Player viewer) {
        ViewerState st = viewers.get(viewer.getUniqueId());
        if (st == null || (st.hiddenCount == 0 && !waypoints.anyHandover()) || WaypointApi.RULE == null) {
            return;
        }
        Location to = viewer.getLocation();
        st.tracks.forEachValue(t -> {
            if (t.waypoint == null) {
                return;
            }
            if (t.hidden instanceof Player) {
                Player target = (Player) t.hidden;
                Location from = target.getLocation();
                LocatorBarDirection.Op op = t.waypoint.next(waypointShows(viewer, target, from, to),
                        LocatorBarDirection.azimuth(from.getX(), from.getZ(), to.getX(), to.getZ()), locatorBarStep);
                sendWaypoint(viewer, target.getUniqueId(), op, t.waypoint.angle());
            } else if (t.hidden == null && t.waypoint.handover() && t.waypointOf != null) {
                // shown again, our direction still there: removed if vanilla would not show the player now
                Player target = t.waypointOf;
                LocatorBarDirection.checkHandover(waypoints, t.waypoint, viewer.getUniqueId(), target.getUniqueId(),
                        pairClient(viewer, target), waypointShows(viewer, target, target.getLocation(), to));
            }
        });
    }

    /**
     * The handover of a pair shown again ends (the player leaves, changes world, goes into vanish, reload): our
     * direction, if still on the client, is removed. Main thread.
     */
    private void dropHandover(Player viewer, Track t) {
        if (t != null && t.hidden == null && t.waypoint != null && t.waypointOf != null) {
            LocatorBarDirection.dropHandover(waypoints, t.waypoint, viewer.getUniqueId(),
                    t.waypointOf.getUniqueId(), pairClient(viewer, t.waypointOf));
        }
    }

    /**
     * Vanish: the staffer has just been hidden from {@code viewer}; if we had hidden them first, their direction
     * leaves the viewer's locator bar now (the anti-ESP never sends it while they are vanished). Main thread.
     */
    public void vanished(Player viewer, Player target) {
        ViewerState st = viewers.get(viewer.getUniqueId());
        Track t = st == null ? null : st.tracks.get(target.getEntityId());
        if (t == null || t.waypoint == null) {
            return;
        }
        if (t.hidden != null && t.hidden.getUniqueId().equals(target.getUniqueId())) {
            sendWaypoint(viewer, target.getUniqueId(), t.waypoint.release(true), 0.0f);
        } else {
            dropHandover(viewer, t); // shown a moment ago, our direction not yet replaced
        }
    }

    /**
     * Our waypoint packet, only an azimuth or a removal, sent past our own filter (sendPacketSilently). With the
     * icon the server last used for that player (style and color), otherwise the default one.
     */
    private void sendWaypoint(Player viewer, UUID target, LocatorBarDirection.Op op, float angle) {
        if (op == LocatorBarDirection.Op.NONE || !viewer.isOnline()) {
            return;
        }
        try {
            Object known = waypoints.icon(target);
            com.github.retrooper.packetevents.protocol.world.waypoint.WaypointIcon icon =
                    known instanceof com.github.retrooper.packetevents.protocol.world.waypoint.WaypointIcon
                            ? (com.github.retrooper.packetevents.protocol.world.waypoint.WaypointIcon) known
                            : new com.github.retrooper.packetevents.protocol.world.waypoint.WaypointIcon(
                                    com.github.retrooper.packetevents.protocol.world.waypoint.WaypointIcon.ICON_STYLE_DEFAULT,
                                    null);
            com.github.retrooper.packetevents.protocol.world.waypoint.WaypointInfo info =
                    op == LocatorBarDirection.Op.UNTRACK
                            ? com.github.retrooper.packetevents.protocol.world.waypoint.EmptyWaypointInfo.EMPTY
                            : new com.github.retrooper.packetevents.protocol.world.waypoint.AzimuthWaypointInfo(angle);
            com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWaypoint.Operation operation =
                    op == LocatorBarDirection.Op.TRACK
                            ? com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWaypoint.Operation.TRACK
                            : op == LocatorBarDirection.Op.UPDATE
                            ? com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWaypoint.Operation.UPDATE
                            : com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWaypoint.Operation.UNTRACK;
            com.github.retrooper.packetevents.PacketEvents.getAPI().getPlayerManager().sendPacketSilently(viewer,
                    new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWaypoint(operation,
                            new com.github.retrooper.packetevents.protocol.world.waypoint.TrackedWaypoint(
                                    com.github.retrooper.packetevents.util.Either.<UUID, String>createLeft(target),
                                    icon, info)));
        } catch (Throwable ignored) {
            // channel closed, or a client without the locator bar: nothing to update
        }
    }

    /** Whoever changes world leaves, at once, the locator bar of those we hid them from, and theirs empties. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        if (viewers.isEmpty()) {
            return;
        }
        Player moved = event.getPlayer();
        int id = moved.getEntityId();
        for (Player viewer : plugin.getServer().getOnlinePlayers()) {
            ViewerState st = viewers.get(viewer.getUniqueId());
            Track t = st == null ? null : st.tracks.get(id);
            if (t != null && t.hidden != null && t.hidden.getUniqueId().equals(moved.getUniqueId())) {
                show(viewer, st, t, moved, true);
            } else {
                dropHandover(viewer, t);
            }
        }
        ViewerState own = viewers.get(moved.getUniqueId());
        if (own != null) {
            List<Track> players = new ArrayList<>();
            own.tracks.forEachValue(t -> {
                if (t.hidden instanceof Player || t.waypoint != null) {
                    players.add(t);
                }
            });
            for (Track t : players) {
                if (t.hidden instanceof Player) {
                    show(moved, own, t, t.hidden, true);
                } else {
                    dropHandover(moved, t);
                }
            }
        }
    }

    // =====================================================================
    //  0.12.1: the arriving entity (Paper, PlayerTrackEntityEvent)
    // =====================================================================

    /**
     * The server is about to send {@code target} to {@code viewer} (spawned, loaded, entered range). If it
     * cannot be seen, the send must be cancelled: the client does not receive it even for one tick. Main thread,
     * inside the server tracker: hideEntity is NOT called here (the normal pass does it, at most {@code stagger}
     * ticks later), it only cancels, and while the send is blocked the server's new attempts are cancelled
     * without recomputing.
     *
     * @return true = cancel the send
     */
    public boolean blockTrackStart(Player viewer, Entity target) {
        if (!enabled || !hideOnTrack || showing || target == viewer) {
            return false;
        }
        if (target instanceof Player ? !hidePlayers : !category(target)) {
            return false;
        }
        if (viewer.getGameMode() == GameMode.SPECTATOR || viewer.hasPermission("prisma.esp.bypass")
                || target.getWorld() != viewer.getWorld() || vanishedFor(viewer, target)) {
            return false;
        }
        ViewerState st = state(viewer.getUniqueId());
        int id = target.getEntityId();
        Track t = st.tracks.get(id);
        long now = dev.prisma.ac.util.Clock.millis();
        if (t != null && t.hidden != null) {
            return true; // hidden by us (hideEntity): it should not even get here
        }
        if (t != null && now < t.blockedUntil) {
            trackBlocked++;
            return true; // already judged unseen: wait for the normal pass
        }
        if (t != null && t.visibleSince != 0L && now - t.visibleSince < graceMillis) {
            trackAllowed++;
            return false; // seen recently
        }
        Location eye = viewer.getEyeLocation();
        Location loc = target.getLocation();
        if (trackedDistance(eye.getX(), eye.getZ(), loc.getX(), loc.getZ()) > range(viewer, target)) {
            return false; // out of our range: not hidden
        }
        double distance = loc.distance(eye);
        if (distance <= alwaysVisible || mustShow(viewer, target, now, t)) {
            trackAllowed++;
            return false;
        }
        World world = viewer.getWorld();
        BukkitVoxels w = voxels.get(world);
        if (w == null || w.getWorld() != world) {
            w = new BukkitVoxels(world);
            voxels.put(world, w);
        }
        double[] eyeNow = {eye.getX(), eye.getY(), eye.getZ()};
        // the predicted eyes as in the normal pass, without touching the state (lastEye)
        double[] prev = st.lastEye;
        double[] predicted = prev == null ? null
                : SightModel.predict(w, eyeNow, prev, tickCounter - prev[3], stagger + 3, 1.5);
        Vector dir = eye.getDirection();
        boolean far = distance > farDistance;
        double[][] views = SightModel.viewpoints(w, eyeNow, predicted, new double[]{dir.getX(), dir.getY(), dir.getZ()},
                thirdPerson && !far);
        int result = trackBudget[0] <= 0 ? SightModel.NO_BUDGET : lineOfSight(w, views, target, trackBudget, far);
        if (result == SightModel.VISIBLE
                || result == SightModel.NO_BUDGET && distance <= STARVE_SHOW_DISTANCE) {
            if (result == SightModel.VISIBLE) {
                Track track = st.track(id);
                track.visibleSince = now;
                track.lastCheck = now;
            }
            trackAllowed++;
            return false;
        }
        // unseen (or budget exhausted and far): blocked; the normal pass hides it or lets it through
        st.track(id).blockedUntil = now + TRACK_BLOCK_MILLIS;
        trackBlocked++;
        return true;
    }

    // =====================================================================
    //  the arriving entity on Spigot (no PlayerTrackEntityEvent): the spawn packet is held back
    // =====================================================================

    /** Spawns held back on the network thread, decided on the next tick: {viewer, entity uuid, entity id}. */
    private final java.util.concurrent.ConcurrentLinkedQueue<Object[]> heldSpawns =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** "viewer:entityId": the spawn we resend ourselves after deciding it can be seen, let through once. */
    private final Set<String> spawnPass = ConcurrentHashMap.newKeySet();

    /**
     * Network thread, Spigot only: an item, a mob or a decoration is about to appear on the client. Without the
     * Paper event the server sends it before anyone can judge it, and an ESP would see it for the ticks before the
     * normal pass hides it (items dropped by someone mining 100 blocks away). Beyond the always-visible distance
     * the packet is held back; on the next tick the same judgment as on Paper decides: hidden, or sent again.
     */
    @Override
    public boolean holdSpawn(com.github.retrooper.packetevents.event.PacketSendEvent event, UUID viewer,
                             dev.prisma.ac.data.PlayerData data) {
        if (!enabled || !hideOnTrack || dev.prisma.ac.compat.Compat.PAPER_TRACK_EVENT || data == null) {
            return false;
        }
        com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity w =
                new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity(event);
        if (spawnPass.remove(viewer + ":" + w.getEntityId()) || !holdable(w.getEntityType())) {
            return false;
        }
        java.util.Optional<UUID> id = w.getUUID();
        if (id.isEmpty()) {
            return false;
        }
        double[] at = data.getPacketPosition();
        if (at != null) {
            com.github.retrooper.packetevents.util.Vector3d pos = w.getPosition();
            double dx = pos.getX() - at[0];
            double dy = pos.getY() - at[1];
            double dz = pos.getZ() - at[2];
            // within reach (the drops of the player's own mining, the mob in front): sent at once, no tick of delay
            double near = Math.max(alwaysVisible + 1.0, 6.0);
            if (dx * dx + dy * dy + dz * dz <= near * near) {
                return false;
            }
        }
        heldSpawns.add(new Object[]{viewer, id.get(), w.getEntityId()});
        return true;
    }

    /** The entity types the hiding handles (as {@link #category}, from the packet's type). */
    private boolean holdable(com.github.retrooper.packetevents.protocol.entity.type.EntityType type) {
        if (type == null || type == com.github.retrooper.packetevents.protocol.entity.type.EntityTypes.PLAYER) {
            return false;
        }
        String name = type.getName().getKey().toUpperCase(java.util.Locale.ROOT);
        if (name.equals("ITEM")) {
            return hideItems;
        }
        if (name.equals("ARMOR_STAND") || name.endsWith("ITEM_FRAME") || name.equals("PAINTING")) {
            return hideDecorations;
        }
        if (!com.github.retrooper.packetevents.protocol.entity.type.EntityTypes.isTypeInstanceOf(type,
                com.github.retrooper.packetevents.protocol.entity.type.EntityTypes.LIVINGENTITY)) {
            return false;
        }
        return hideMobs && !(name.equals("ENDER_DRAGON") || name.equals("WITHER") || name.equals("GHAST")
                || name.equals("HAPPY_GHAST") || name.equals("GIANT") || name.equals("WARDEN"));
    }

    /**
     * Main thread, every tick: the held spawns. Unseen: hidden like the normal pass does (the client never got
     * it). Seen: the server sends it again (hide and show), and that spawn passes.
     */
    private void decideHeldSpawns() {
        Object[] held;
        while ((held = heldSpawns.poll()) != null) {
            Player viewer = plugin.getServer().getPlayer((UUID) held[0]);
            Entity target = plugin.getServer().getEntity((UUID) held[1]);
            if (viewer == null || target == null || !target.isValid()) {
                continue; // gone: nothing to send
            }
            ViewerState st = state(viewer.getUniqueId());
            Track t = st.tracks.get(target.getEntityId());
            if (t != null && t.hidden != null) {
                continue; // already hidden by us
            }
            if (blockTrackStart(viewer, target)) {
                hide(viewer, st, st.track(target.getEntityId()), target);
                continue;
            }
            spawnPass.add(viewer.getUniqueId() + ":" + held[2]);
            showing = true;
            try {
                viewer.hideEntity(plugin, target);
                viewer.showEntity(plugin, target);
            } finally {
                showing = false;
            }
        }
    }

    /**
     * We had kept the player in the TAB; if in the meantime a vanish
     * plugin hid them, the server no longer sends anything and the entry
     * would stay there. We remove it ourselves.
     */
    private void fixTab(Player viewer, Player target) {
        if (viewer.canSee(target) || !viewer.isOnline()) {
            return;
        }
        try {
            com.github.retrooper.packetevents.PacketEvents.getAPI().getPlayerManager().sendPacket(viewer,
                    new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove(
                            target.getUniqueId()));
        } catch (Throwable ignored) {
            // without PacketEvents ready: the entry stays until rejoin
        }
    }

    private void showEverything(Player viewer) {
        showEverything(viewer, false);
    }

    /** @param untrack our directions leave the locator bar (shutdown, reload) instead of waiting */
    private void showEverything(Player viewer, boolean untrack) {
        ViewerState st = viewers.get(viewer.getUniqueId());
        if (st == null || st.hiddenCount == 0 && !(untrack && waypoints.anyHandover())) {
            return;
        }
        List<Entity> mine = new ArrayList<>(st.hiddenCount);
        st.tracks.forEachValue(t -> {
            if (t.hidden != null) {
                if (t.waypoint != null && t.hidden instanceof Player) {
                    releaseWaypoint(viewer, t, (Player) t.hidden, untrack || vanishedFor(viewer, t.hidden));
                }
                mine.add(t.hidden);
                t.hidden = null;
            } else if (untrack) {
                dropHandover(viewer, t);
            }
        });
        st.hiddenCount = 0;
        for (Entity target : mine) {
            if (vanishedFor(viewer, target)) {
                continue;
            }
            if (target instanceof Player) {
                viewer.showPlayer(plugin, (Player) target);
                fixTab(viewer, (Player) target);
            } else {
                viewer.showEntity(plugin, target);
            }
        }
    }

    /** Dead or unloaded entities: removed from the maps. */
    private void cleanup() {
        long now = dev.prisma.ac.util.Clock.millis();
        if (spawnPass.size() > 1000) {
            spawnPass.clear(); // resends whose spawn never came (entity gone in the meantime)
        }
        // Dead or unloaded entities: they are "shown again" before being forgotten.
        // Bukkit remembers the hidden ones by UUID: a dead player (not
        // "valid" on the death screen) would stay invisible even after
        // respawning, a mob that went through a portal even on the other side.
        for (Map.Entry<UUID, ViewerState> entry : viewers.entrySet()) {
            Player viewer = plugin.getServer().getPlayer(entry.getKey());
            ViewerState st = entry.getValue();
            for (int id : st.tracks.keySnapshot()) {
                Track t = st.tracks.get(id);
                if (t.hidden != null && !t.hidden.isValid()) {
                    if (viewer != null) {
                        show(viewer, st, t, t.hidden);
                    } else {
                        t.hidden = null;
                        st.hiddenCount--;
                    }
                }
                // old timestamps are forgotten (like the old maps: 60 s, expired forced ones)
                if (now - t.visibleSince > 60_000L) {
                    t.visibleSince = 0L;
                }
                if (now - t.lastCheck > 60_000L) {
                    t.lastCheck = 0L;
                }
                if (now > t.forcedUntil) {
                    t.forcedUntil = 0L;
                }
                if (t.hidden == null && t.visibleSince == 0L && t.lastCheck == 0L && t.forcedUntil == 0L
                        && (t.waypoint == null || !t.waypoint.handover())) {
                    st.tracks.remove(id);
                }
            }
        }
        for (int id : motion.keySnapshot()) {
            if (tickCounter - motion.get(id)[3] > 200) {
                motion.remove(id);
            }
        }
        voxels.keySet().removeIf(world -> plugin.getServer().getWorld(world.getUID()) != world);
    }

    /** On shutdown everything is shown again: nobody must stay invisible. */
    public void showAll() {
        for (Player viewer : plugin.getServer().getOnlinePlayers()) {
            showEverything(viewer, true);
        }
        viewers.clear();
        suppressTabRemove.clear();
        waypoints.clear();
    }

    /** Whoever hits you (even from afar, with an arrow) is visible for 3 seconds. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        if (!enabled || !(event.getEntity() instanceof Player)) {
            return;
        }
        Player victim = (Player) event.getEntity();
        Entity damager = event.getDamager();
        if (damager instanceof Projectile) {
            ProjectileSource shooter = ((Projectile) damager).getShooter();
            if (shooter instanceof Entity) {
                damager = (Entity) shooter;
            }
        }
        ViewerState st = state(victim.getUniqueId());
        Track t = st.track(damager.getEntityId());
        t.forcedUntil = dev.prisma.ac.util.Clock.millis() + 3000L;
        show(victim, st, t, damager);
    }

    /**
     * Whoever leaves is shown again to everyone BEFORE the server sends the
     * TAB removal: the server sends it only to those who "see" them, and the entry
     * would stay stuck in the list of whoever had hidden them.
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onQuit(PlayerQuitEvent event) {
        Player quitting = event.getPlayer();
        UUID q = quitting.getUniqueId();
        for (Player viewer : plugin.getServer().getOnlinePlayers()) {
            ViewerState st = viewers.get(viewer.getUniqueId());
            Track t = st == null ? null : st.tracks.get(quitting.getEntityId());
            if (t != null && t.hidden != null) {
                t.hidden = null;
                st.hiddenCount--;
                if (t.waypoint != null) {
                    releaseWaypoint(viewer, t, quitting, true); // no fixed point of someone who left
                }
                if (!vanishedFor(viewer, quitting)) {
                    viewer.showPlayer(plugin, quitting);
                }
            } else {
                dropHandover(viewer, t); // shown a moment ago, our direction not yet replaced
            }
        }
        showEverything(quitting);
        viewers.remove(q);
        suppressTabRemove.removeIf(k -> k.startsWith(q.toString()) || k.endsWith(q.toString()));
        waypoints.forget(q);
    }

    public void forget(UUID uuid) {
        viewers.remove(uuid);
        waypoints.forget(uuid);
    }
}
