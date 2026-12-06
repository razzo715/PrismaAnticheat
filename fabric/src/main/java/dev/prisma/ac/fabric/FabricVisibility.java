package dev.prisma.ac.fabric;

import dev.prisma.ac.esp.LocatorBarDirection;
import dev.prisma.ac.esp.SightModel;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.platform.ConfigView;
import dev.prisma.ac.util.Clock;
import dev.prisma.ac.util.IntMap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.HangingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Entity anti-ESP on Fabric, the same decisions as the plugin's VisibilityService: what a client could not
 * see (behind a wall) is not sent to it, so an ESP has nothing to draw. The line of sight is the shared
 * {@link SightModel}.
 *
 * Hiding works inside the server's own entity tracker (the TrackedEntity mixin): a hidden entity counts as
 * "not for this player" there, so the tracker removes it from the client and does not send it again until it
 * is shown. An entity arriving unseen (spawned, loaded, walked into range) is not sent at all. Unlike Bukkit's
 * hidePlayer, the TAB list is never touched. Tracking distances are vanilla's (per entity type, capped by the
 * view distance).
 *
 * The locator bar (as on Paper): the server's waypoint decision leaves a hidden pair out
 * ({@link FabricWaypoints}), and a hidden player stays on the viewer's locator bar only as a direction
 * ({@link LocatorBarDirection}), never as a block or a chunk. Shown again, the server's waypoint replaces it at once.
 */
final class FabricVisibility {

    /** margin around the target (blocks) */
    private static final double MARGIN = 0.3;
    /** how far the "predicted" target can move (blocks) */
    private static final double MAX_SHIFT = 2.0;
    /** blocks traversed per ray, on average: the budget in rays becomes a budget in blocks */
    private static final int VOXELS_PER_RAY = 32;
    /** hidden and not rechecked for this long (budget exhausted): shown again */
    private static final long STARVE_MILLIS = 300L;
    /** ...but only within this distance (blocks): farther away it waits for its check, hidden */
    private static final double STARVE_SHOW_DISTANCE = 16.0;
    /** how long the send of an entity that arrives unseen stays blocked, waiting for the normal pass */
    private static final long TRACK_BLOCK_MILLIS = 500L;
    /** far targets are rechecked less often, and are not shown again due to budget starvation before this */
    private static final long STARVE_FAR_MILLIS = 2500L;

    private final PrismaFabric mod;

    private volatile boolean enabled;
    private boolean hidePlayers = true;
    private boolean hideMobs = true;
    private boolean hideItems = true;
    private boolean hideDecorations = true;
    private double maxDistance = 64.0;
    private double entityDistance = 48.0;
    private double alwaysVisible = 2.0;
    private long graceMillis = 700L;
    private int stagger = 2;
    private int rayBudget = 4000;
    private boolean thirdPerson = true;
    private boolean hideOnTrack = true;
    private double farDistance = 40.0;
    private long farIntervalMs = 400L;
    private int tickCounter;
    /** sends of arriving entities blocked and let through (/prisma esp) */
    private long trackBlocked;
    private long trackAllowed;

    /** A target of a player, with the sort key computed once. */
    private static final class Slot {
        final Entity entity;
        final int id;
        final Track track;
        final boolean hidden;
        final long lastChecked;

        Slot(Entity entity, Track track) {
            this.entity = entity;
            this.id = entity.getId();
            this.track = track;
            this.hidden = track != null && track.hidden != null;
            this.lastChecked = track == null ? 0L : track.lastCheck;
        }
    }

    /** Everything a player knows about ONE entity. */
    private static final class Track {
        /** non-null = hidden by us */
        Entity hidden;
        long lastCheck;
        long visibleSince;
        /** force-shown until (it hit you) */
        long forcedUntil;
        int seenPass;
        /** send blocked until (arrived unseen: the next pass hides it) */
        long blockedUntil;
        /** a hidden player on the viewer's locator bar (null for the other entities) */
        LocatorBarDirection.Pair waypoint;
    }

    /** The state of a viewing player. Main thread only. */
    private static final class ViewerState {
        final IntMap<Track> tracks = new IntMap<>(64);
        int hiddenCount;
        int pass;
        /** last eye: x, y, z, tick */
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

    private final Map<ServerLevel, FabricVoxels> voxels = new HashMap<>();
    /** entity id -> x, y, z, tick, vx, vy, vz */
    private final IntMap<double[]> motion = new IntMap<>(256);
    private final Map<UUID, ViewerState> viewers = new HashMap<>();
    private final int[] trackBudget = {0};
    /** inside one of our show() calls: the tracker's immediate send is not judged */
    private boolean showing;
    /** the pairs whose server waypoint packets are dropped (read by the Connection mixin, any thread) */
    private final LocatorBarDirection.Filter waypoints = new LocatorBarDirection.Filter();
    private boolean locatorBar = true;
    private double locatorBarStep = LocatorBarDirection.DEFAULT_STEP;

    FabricVisibility(PrismaFabric mod) {
        this.mod = mod;
    }

    void load(ConfigView config) {
        this.enabled = config.getBoolean("antiEsp.enabled", true);
        this.maxDistance = config.getDouble("antiEsp.maxDistance", 64.0);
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
        if (!enabled) {
            showAll();
        }
    }

    boolean isEnabled() {
        return enabled;
    }

    // =====================================================================
    //  how far the server sends entities
    // =====================================================================

    /** The tracker never sends beyond the view distance (in blocks). */
    private double viewCap() {
        MinecraftServer server = mod.server();
        int chunks = server == null ? 10 : server.getPlayerList().getViewDistance();
        return Math.max(32.0, chunks * 16.0);
    }

    /** How far this target is hidden: vanilla's tracking distance, never less than the configured one. */
    private double range(double viewCap, Entity target) {
        double configured = target instanceof ServerPlayer ? maxDistance : entityDistance;
        double tracking = Math.min(target.getType().clientTrackingRange() * 16.0, viewCap);
        return Math.max(configured, tracking + 2.0);
    }

    /** The tracker looks only at the horizontal distance. */
    private static double trackedDistance(double viewerX, double viewerZ, double targetX, double targetZ) {
        return Math.hypot(viewerX - targetX, viewerZ - targetZ);
    }

    private boolean category(Entity e) {
        if (e instanceof ItemEntity) {
            return hideItems;
        }
        if (e instanceof ArmorStand || e instanceof HangingEntity) {
            return hideDecorations;
        }
        if (e instanceof LivingEntity) {
            if (!hideMobs) {
                return false;
            }
            String type = PrismaFabric.bukkitTypeName(e);
            // bosses and giants: too big for the point-based line of sight
            return !(type.equals("ENDER_DRAGON") || type.equals("WITHER") || type.equals("GHAST")
                    || type.equals("HAPPY_GHAST") || type.equals("GIANT") || type.equals("WARDEN"));
        }
        return false;
    }

    private static boolean seesAll(ServerPlayer viewer) {
        return viewer.isSpectator() || Perms.has(viewer, "prisma.esp.bypass");
    }

    // =====================================================================
    //  every tick (main thread)
    // =====================================================================

    void tick(MinecraftServer server) {
        if (!enabled) {
            return;
        }
        tickCounter++;
        if (tickCounter % 200 == 0) {
            cleanup(server);
        }
        for (FabricVoxels v : voxels.values()) {
            v.clear();
        }
        // a quarter of the budget for the entities arriving in this tick
        trackBudget[0] = Math.max(400, rayBudget * VOXELS_PER_RAY / 4);
        List<ServerPlayer> players = new ArrayList<>(server.getPlayerList().getPlayers());
        List<ServerPlayer> due = new ArrayList<>();
        for (int i = 0; i < players.size(); i++) {
            if (i % stagger == tickCounter % stagger) {
                due.add(players.get(i));
            }
        }
        if (due.isEmpty()) {
            return;
        }
        // the budget (in blocks traversed) split among those whose turn it is now
        int share = Math.max(400, rayBudget * VOXELS_PER_RAY / due.size());
        for (ServerPlayer viewer : due) {
            if (seesAll(viewer)) {
                showEverything(viewer);
                continue;
            }
            evaluate(viewer, players, new int[]{share});
            updateWaypoints(viewer);
        }
    }

    private FabricVoxels voxels(ServerLevel level) {
        return voxels.computeIfAbsent(level, FabricVoxels::new);
    }

    private void evaluate(ServerPlayer viewer, List<ServerPlayer> players, int[] budget) {
        ServerLevel world = viewer.level();
        FabricVoxels w = voxels(world);
        Vec3 eye = viewer.getEyePosition();
        double[] eyeNow = {eye.x, eye.y, eye.z};
        ViewerState st = state(viewer.getUUID());
        double[] predicted = predictEye(w, st, eyeNow);
        Vec3 dir = viewer.getLookAngle();
        double[] look = {dir.x, dir.y, dir.z};
        double[][] views = SightModel.viewpoints(w, eyeNow, predicted, look, thirdPerson);
        double[][] coarseViews = SightModel.viewpoints(w, eyeNow, predicted, look, false);

        int pass = ++st.pass;
        List<Slot> targets = new ArrayList<>();
        long now = Clock.millis();
        double farSq = farDistance * farDistance;
        double cap = viewCap();
        if (hidePlayers) {
            for (ServerPlayer target : players) {
                if (target == viewer) {
                    continue;
                }
                Track t = st.tracks.get(target.getId());
                if (target.level() != world) {
                    show(viewer, st, t, target);
                    continue;
                }
                if (t != null) {
                    t.seenPass = pass;
                }
                long last = t == null ? 0L : t.lastCheck;
                double dx = target.getX() - eye.x;
                double dz = target.getZ() - eye.z;
                if (last != 0L && now - last < farIntervalMs && dx * dx + dz * dz > farSq) {
                    continue;
                }
                targets.add(new Slot(target, t));
            }
        }
        if (hideMobs || hideItems || hideDecorations) {
            double r = cap + 2.0;
            AABB area = new AABB(eye.x - r, world.getMinY(), eye.z - r, eye.x + r, world.getMaxY() + 1, eye.z + r);
            for (Entity e : world.getEntities((Entity) null, area, e -> !(e instanceof ServerPlayer) && category(e))) {
                Track t = st.tracks.get(e.getId());
                long last = 0L;
                if (t != null) {
                    t.seenPass = pass; // in range: if it is hidden, it stays ours
                    last = t.lastCheck;
                }
                double dx = e.getX() - eye.x;
                double dz = e.getZ() - eye.z;
                if (last != 0L && now - last < farIntervalMs && dx * dx + dz * dz > farSq) {
                    continue; // far away and checked recently
                }
                targets.add(new Slot(e, t));
            }
        }
        // hidden first, then visible; within each, first those not checked for the longest time
        targets.sort((a, b) -> a.hidden != b.hidden ? (a.hidden ? -1 : 1) : Long.compare(a.lastChecked, b.lastChecked));
        for (Slot s : targets) {
            update(viewer, st, s, w, eye, views, coarseViews, range(cap, s.entity), budget, now);
        }
        // hidden by us and out of range (or dead, or in another world)
        if (st.hiddenCount > 0) {
            List<Track> gone = new ArrayList<>();
            st.tracks.forEachValue(t -> {
                if (t.hidden != null && t.seenPass != pass) {
                    gone.add(t);
                }
            });
            for (Track t : gone) {
                show(viewer, st, t, t.hidden);
            }
        }
    }

    private ViewerState state(UUID viewer) {
        return viewers.computeIfAbsent(viewer, u -> new ViewerState());
    }

    /** Where the eyes will be a few ticks from now (whoever turns the corner), or null if standing still. */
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
        int id = target.getId();
        double[] m = motion.get(id);
        if (m != null && m[3] == tickCounter) {
            return m;
        }
        double[] next = {target.getX(), target.getY(), target.getZ(), tickCounter, 0, 0, 0};
        if (m == null && !(target instanceof ServerPlayer)) {
            Vec3 v = target.getDeltaMovement(); // first check: for mobs the server already knows the velocity
            next[4] = v.x;
            next[5] = v.y;
            next[6] = v.z;
        } else if (m != null) {
            double ticks = tickCounter - m[3];
            if (ticks > 0 && ticks <= 20) {
                next[4] = (target.getX() - m[0]) / ticks;
                next[5] = (target.getY() - m[1]) / ticks;
                next[6] = (target.getZ() - m[2]) / ticks;
                if (next[4] * next[4] + next[5] * next[5] + next[6] * next[6] > 16.0) {
                    next[4] = next[5] = next[6] = 0; // teleport
                }
            }
        }
        motion.put(id, next);
        return next;
    }

    private void update(ServerPlayer viewer, ViewerState st, Slot slot, FabricVoxels w, Vec3 eye, double[][] views,
                        double[][] coarseViews, double range, int[] budget, long now) {
        Entity target = slot.entity;
        Track t = slot.track;
        double distance = target.position().distanceTo(eye);
        if (trackedDistance(eye.x, eye.z, target.getX(), target.getZ()) > range) {
            // out of range the server's tracking distance takes care of it: shown again if hidden by us
            show(viewer, st, t, target);
            return;
        }
        boolean far = distance > farDistance;
        long last = t == null ? 0L : t.lastCheck;
        if (far && last != 0L && now - last < farIntervalMs) {
            return;
        }
        boolean shouldSee;
        if (distance <= alwaysVisible || mustShow(viewer, target, now, t)) {
            shouldSee = true;
        } else {
            int result = budget[0] <= 0 ? SightModel.NO_BUDGET
                    : lineOfSight(w, far ? coarseViews : views, target, budget, far);
            if (result == SightModel.NO_BUDGET) {
                // budget exhausted: whoever has been hidden too long without a check is shown again, if close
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
            t.blockedUntil = 0L; // arrival blocked but now visible: the tracker sends it on the next attempt
            show(viewer, st, t, target);
            return;
        }
        if (t.visibleSince != 0L && now - t.visibleSince < graceMillis) {
            return;
        }
        hide(viewer, st, t, target);
    }

    private boolean mustShow(ServerPlayer viewer, Entity target, long now, Track track) {
        if (target.isCurrentlyGlowing()) {
            return true; // Glowing is visible through walls in vanilla too
        }
        if (!(target instanceof ServerPlayer) && target.isCustomNameVisible() && target.hasCustomName()) {
            return true; // always-visible names (holograms, named mobs) are visible through walls in vanilla
        }
        if (target instanceof ArmorStand stand && stand.isMarker()) {
            return true; // marker: no box, usually holograms and decorations
        }
        if (viewer.getVehicle() == target || target.getVehicle() == viewer) {
            return true;
        }
        if (target instanceof Leashable leashed && leashed.getLeashHolder() == viewer) {
            return true;
        }
        if (target instanceof OwnableEntity pet && pet.getOwnerReference() != null
                && viewer.getUUID().equals(pet.getOwnerReference().getUUID())) {
            return true;
        }
        return track != null && now < track.forcedUntil;
    }

    // =====================================================================
    //  line of sight
    // =====================================================================

    /** Could the target be seen? Its box (with vehicle and passengers), enlarged and moved ahead. */
    private int lineOfSight(FabricVoxels w, double[][] views, Entity target, int[] budget, boolean coarse) {
        Entity root = target;
        for (int i = 0; i < 4 && root.getVehicle() != null; i++) {
            root = root.getVehicle();
        }
        AABB b = withPassengers(root.getBoundingBox(), root, 0);
        double[] v = velocity(root);
        double[] real = {b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ};
        double[] box = SightModel.expand(real[0], real[1], real[2], real[3], real[4], real[5],
                v[4], v[5], v[6], stagger + 3, MAX_SHIFT, MARGIN);
        return SightModel.visible(w, views, SightModel.points(real, box, coarse), budget);
    }

    private static AABB withPassengers(AABB box, Entity vehicle, int depth) {
        if (depth > 3) {
            return box;
        }
        for (Entity passenger : vehicle.getPassengers()) {
            box = withPassengers(box.minmax(passenger.getBoundingBox()), passenger, depth + 1);
        }
        return box;
    }

    // =====================================================================
    //  hide / show (through the server's entity tracker)
    // =====================================================================

    private void hide(ServerPlayer viewer, ViewerState st, Track t, Entity target) {
        if (t.hidden != null) {
            return;
        }
        t.hidden = target; // from here the server's waypoint decision leaves the pair out too
        st.hiddenCount++;
        if (target instanceof ServerPlayer player) {
            // the filter first, then the tracker and the server's waypoint connection (closed, its removal dropped),
            // then our direction in place of the vanilla dot the client still has
            if (t.waypoint == null) {
                t.waypoint = new LocatorBarDirection.Pair();
            }
            LocatorBarDirection.hide(waypoints, t.waypoint, viewer.getUUID(), player.getUUID(), client(viewer, player),
                    waypointShows(viewer, player), azimuth(player, viewer), locatorBarStep);
            return;
        }
        FabricTracker.update(target, viewer); // the tracker now removes it from the client
        if (target instanceof LivingEntity living) {
            FabricWaypoints.decide(viewer, living); // a mob given a waypoint: its dot leaves with it
        }
    }

    private void show(ServerPlayer viewer, ViewerState st, Track t, Entity target) {
        if (t == null || t.hidden == null) {
            return;
        }
        t.hidden = null;
        t.blockedUntil = 0L;
        st.hiddenCount--;
        if (t.waypoint != null && target instanceof ServerPlayer player) {
            if (player.isRemoved() || player.level() != viewer.level() || vanishedFor(viewer, player)) {
                // left, in another world, or in vanish: our direction leaves now, the server has nothing to send
                LocatorBarDirection.release(waypoints, t.waypoint, viewer.getUUID(), player.getUUID(),
                        client(viewer, player), true);
            } else {
                // the server decides now: its waypoint replaces our direction within this call, or ours leaves
                LocatorBarDirection.showNow(waypoints, t.waypoint, viewer.getUUID(), player.getUUID(),
                        client(viewer, player), () -> reveal(viewer, player));
                return;
            }
        }
        if (target.isRemoved()) {
            return; // gone: nothing to send
        }
        reveal(viewer, target);
    }

    /** The server shows the entity again: the tracker sends it if it is in range, the locator bar gets its dot. */
    private void reveal(ServerPlayer viewer, Entity target) {
        showing = true;
        try {
            FabricTracker.update(target, viewer); // the tracker sends it again if it is in range
        } finally {
            showing = false;
        }
        if (target instanceof LivingEntity living) {
            FabricWaypoints.decide(viewer, living); // the server's waypoint, made now
        }
    }

    /**
     * From the tracker (TrackedEntity mixin, main thread): may {@code target} be in {@code viewer}'s world? Called
     * only when vanilla would send it. A hidden one may not; one arriving unseen is blocked until the normal pass
     * decides.
     *
     * @param alreadySent the client already has it
     */
    boolean allowTrack(ServerPlayer viewer, Entity target, boolean alreadySent) {
        if (!enabled || target == viewer) {
            return true;
        }
        ViewerState st = viewers.get(viewer.getUUID());
        Track t = st == null ? null : st.tracks.get(target.getId());
        if (t != null && t.hidden != null) {
            return false;
        }
        return alreadySent || !blockTrackStart(viewer, target);
    }

    /**
     * The tracker is about to send {@code target} to {@code viewer} (spawned, loaded, entered range). If it
     * cannot be seen the send is cancelled: the client does not receive it even for one tick.
     *
     * @return true = cancel the send
     */
    private boolean blockTrackStart(ServerPlayer viewer, Entity target) {
        if (!hideOnTrack || showing) {
            return false;
        }
        if (target instanceof ServerPlayer ? !hidePlayers : !category(target)) {
            return false;
        }
        if (seesAll(viewer) || target.level() != viewer.level()) {
            return false;
        }
        ViewerState st = state(viewer.getUUID());
        int id = target.getId();
        Track t = st.tracks.get(id);
        long now = Clock.millis();
        if (t != null && now < t.blockedUntil) {
            trackBlocked++;
            return true; // already judged unseen: wait for the normal pass
        }
        if (t != null && t.visibleSince != 0L && now - t.visibleSince < graceMillis) {
            trackAllowed++;
            return false; // seen recently
        }
        Vec3 eye = viewer.getEyePosition();
        if (trackedDistance(eye.x, eye.z, target.getX(), target.getZ()) > range(viewCap(), target)) {
            return false; // out of our range: not hidden
        }
        double distance = target.position().distanceTo(eye);
        if (distance <= alwaysVisible || mustShow(viewer, target, now, t)) {
            trackAllowed++;
            return false;
        }
        FabricVoxels w = voxels(viewer.level());
        double[] eyeNow = {eye.x, eye.y, eye.z};
        // the predicted eyes as in the normal pass, without touching the state (lastEye)
        double[] prev = st.lastEye;
        double[] predicted = prev == null ? null
                : SightModel.predict(w, eyeNow, prev, tickCounter - prev[3], stagger + 3, 1.5);
        Vec3 dir = viewer.getLookAngle();
        boolean far = distance > farDistance;
        double[][] views = SightModel.viewpoints(w, eyeNow, predicted, new double[]{dir.x, dir.y, dir.z},
                thirdPerson && !far);
        int result = trackBudget[0] <= 0 ? SightModel.NO_BUDGET : lineOfSight(w, views, target, trackBudget, far);
        if (result == SightModel.VISIBLE || result == SightModel.NO_BUDGET && distance <= STARVE_SHOW_DISTANCE) {
            if (result == SightModel.VISIBLE) {
                Track track = st.track(id);
                track.visibleSince = now;
                track.lastCheck = now;
            }
            trackAllowed++;
            return false;
        }
        st.track(id).blockedUntil = now + TRACK_BLOCK_MILLIS;
        trackBlocked++;
        return true;
    }

    private void showEverything(ServerPlayer viewer) {
        ViewerState st = viewers.get(viewer.getUUID());
        if (st == null || st.hiddenCount == 0) {
            return;
        }
        List<Track> mine = new ArrayList<>(st.hiddenCount);
        st.tracks.forEachValue(t -> {
            if (t.hidden != null) {
                mine.add(t);
            }
            t.blockedUntil = 0L;
        });
        for (Track t : mine) {
            show(viewer, st, t, t.hidden);
        }
    }

    // =====================================================================
    //  /prisma esp <player>
    // =====================================================================

    /** What the anti-ESP decides for the entities near {@code viewer}, nearest first. Main thread. */
    List<String> diagnose(ServerPlayer viewer, int max) {
        List<String> out = new ArrayList<>();
        out.add("&7anti-ESP " + (enabled ? Lang.t("&aacceso", "&aon") : Lang.t("&cSPENTO", "&cOFF"))
                + Lang.t("&7, sempre visibile entro &f", "&7, always visible within &f") + alwaysVisible
                + Lang.t("&7 blocchi, mob &f", "&7 blocks, mobs &f") + hideMobs + Lang.t("&7, giocatori &f", "&7, players &f")
                + hidePlayers + Lang.t("&7, terza persona &f", "&7, third person &f") + thirdPerson
                + "&7, budget &f" + rayBudget * VOXELS_PER_RAY + Lang.t("&7 blocchi/tick", "&7 blocks/tick"));
        out.add(Lang.t("&7arrivi (tracker del server): ", "&7arrivals (server tracker): ") + (hideOnTrack
                ? "&f" + trackBlocked + Lang.t("&7 bloccati (non visti), &f", "&7 blocked (not seen), &f") + trackAllowed
                + Lang.t("&7 lasciati passare", "&7 let through")
                : Lang.t("&8non attivo (hideOnTrack: false)", "&8inactive (hideOnTrack: false)")));
        out.add("&7locator bar: " + (!locatorBar
                ? Lang.t("&7chi e' nascosto ne esce (locatorBar: false)", "&7hidden players leave it (locatorBar: false)")
                : Lang.t("&7chi e' nascosto resta come direzione, a passi di &f", "&7hidden players stay as a direction, in steps of &f")
                + locatorBarStep + Lang.t("&7 gradi", "&7 degrees"))
                + Lang.t("&7, coppie nascoste &f", "&7, hidden pairs &f") + waypoints.hiddenPairs());
        double cap = viewCap();
        out.add(Lang.t("&7raggio (in pianta, a ogni quota): vanilla per tipo, taglio della distanza di visualizzazione &f",
                "&7range (horizontal, at any height): vanilla per type, view-distance cap &f") + Math.round(cap)
                + Lang.t("&7, lontani da &f", "&7, far beyond &f") + farDistance + Lang.t("&7 (ogni ", "&7 (every ")
                + farIntervalMs + " ms)");
        if (seesAll(viewer)) {
            out.add("&c" + viewer.getGameProfile().name() + Lang.t(" e' spettatore o ha prisma.esp.bypass: vede tutto",
                    " is a spectator or has prisma.esp.bypass: sees everything"));
        }
        ServerLevel world = viewer.level();
        FabricVoxels w = voxels(world);
        Vec3 eye = viewer.getEyePosition();
        double[] eyeNow = {eye.x, eye.y, eye.z};
        ViewerState vst = viewers.get(viewer.getUUID());
        double[] prev = vst == null ? null : vst.lastEye;
        double[] predicted = prev == null ? null
                : SightModel.predict(w, eyeNow, prev, Math.max(1.0, tickCounter - prev[3]), stagger + 3, 1.5);
        Vec3 dir = viewer.getLookAngle();
        double[] look = {dir.x, dir.y, dir.z};
        double[][] views = SightModel.viewpoints(w, eyeNow, predicted, look, thirdPerson);
        double[][] coarseViews = SightModel.viewpoints(w, eyeNow, predicted, look, false);
        out.add(Lang.t("&7occhi a y=&f", "&7eyes at y=&f") + Math.round(eye.y * 10.0) / 10.0
                + Lang.t("&7, punti di vista: &f", "&7, viewpoints: &f") + views.length
                + Lang.t("&7, nascoste da noi: &f", "&7, hidden by us: &f") + (vst == null ? 0 : vst.hiddenCount));
        List<Entity> targets = new ArrayList<>();
        for (ServerPlayer p : world.players()) {
            if (p != viewer) {
                targets.add(p);
            }
        }
        double r = cap + 2.0;
        AABB area = new AABB(eye.x - r, world.getMinY(), eye.z - r, eye.x + r, world.getMaxY() + 1, eye.z + r);
        targets.addAll(world.getEntities((Entity) null, area, e -> !(e instanceof ServerPlayer) && category(e)));
        targets.sort(java.util.Comparator.comparingDouble(e -> e.position().distanceToSqr(eye)));
        long now = Clock.millis();
        int shown = 0;
        for (Entity target : targets) {
            if (shown++ >= max) {
                out.add(Lang.t("&8... altre ", "&8... more: ") + (targets.size() - max));
                break;
            }
            double distance = target.position().distanceTo(eye);
            double flat = trackedDistance(eye.x, eye.z, target.getX(), target.getZ());
            double dy = target.getY() - viewer.getY();
            Track tr = vst == null ? null : vst.tracks.get(target.getId());
            boolean ours = tr != null && tr.hidden != null;
            double range = range(cap, target);
            String reason;
            if (target instanceof ServerPlayer && !hidePlayers) {
                // players are listed even when the config does not hide them: say so, not the line of sight
                reason = Lang.t("categoria non nascosta (antiEsp.entities.players: false)",
                        "category not hidden (antiEsp.entities.players: false)");
            } else if (flat > range) {
                reason = Lang.t("fuori raggio (", "out of range (") + Math.round(range)
                        + Lang.t(" in pianta: il server non la manda)", " horizontal: the server does not send it)");
            } else if (distance <= alwaysVisible) {
                reason = Lang.t("entro il raggio sempre visibile", "within the always-visible radius");
            } else if (mustShow(viewer, target, now, tr)) {
                reason = Lang.t("sempre mostrata (glowing, nome, mezzo, tuo animale, ti ha colpito)",
                        "always shown (glowing, name tag, vehicle, your pet, hit you)");
            } else {
                boolean far = distance > farDistance;
                int[] budget = {Integer.MAX_VALUE / 2};
                int res = lineOfSight(w, far ? coarseViews : views, target, budget, far);
                int used = Integer.MAX_VALUE / 2 - budget[0];
                reason = Lang.t("linea di vista", "line of sight") + (far ? Lang.t(" (lontana)", " (far)") : "") + ": "
                        + (res == SightModel.VISIBLE ? Lang.t("&aVISIBILE", "&aVISIBLE") : Lang.t("&cNASCOSTA", "&cHIDDEN"))
                        + " &7(" + used + Lang.t(" blocchi attraversati)", " blocks crossed)");
            }
            Boolean sent = FabricTracker.sentTo(target, viewer);
            out.add((ours ? Lang.t("&c[nascosta] ", "&c[hidden] ") : Lang.t("&a[mostrata] ", "&a[shown] ")) + "&f"
                    + PrismaFabric.bukkitTypeName(target).toLowerCase(java.util.Locale.ROOT)
                    + " &8#" + target.getId() + " &7d=&f" + Math.round(distance * 10.0) / 10.0
                    + Lang.t(" &7pianta=&f", " &7flat=&f") + Math.round(flat * 10.0) / 10.0
                    + " &7dy=&f" + (dy >= 0 ? "+" : "") + Math.round(dy * 10.0) / 10.0
                    + Lang.t(" &7inviata=&f", " &7sent=&f") + (sent == null ? "?" : sent)
                    + (ours && tr.waypoint != null ? Lang.t(" &7barra=&f", " &7bar=&f")
                    + (tr.waypoint.sent() ? Lang.t("direzione", "direction") : "-") : "")
                    + " &7-> " + reason);
        }
        if (targets.isEmpty()) {
            out.add(Lang.t("&7nessuna entita' entro ", "&7no entities within ") + Math.round(r)
                    + Lang.t(" blocchi", " blocks"));
        }
        return out;
    }

    /** Removed entities and old timestamps are forgotten. */
    private void cleanup(MinecraftServer server) {
        long now = Clock.millis();
        for (Map.Entry<UUID, ViewerState> entry : viewers.entrySet()) {
            ServerPlayer viewer = server.getPlayerList().getPlayer(entry.getKey());
            ViewerState st = entry.getValue();
            for (int id : st.tracks.keySnapshot()) {
                Track t = st.tracks.get(id);
                if (t.hidden != null && t.hidden.isRemoved()) {
                    if (viewer != null) {
                        show(viewer, st, t, t.hidden);
                    } else {
                        t.hidden = null;
                        st.hiddenCount--;
                    }
                }
                if (now - t.visibleSince > 60_000L) {
                    t.visibleSince = 0L;
                }
                if (now - t.lastCheck > 60_000L) {
                    t.lastCheck = 0L;
                }
                if (now > t.forcedUntil) {
                    t.forcedUntil = 0L;
                }
                if (t.hidden == null && t.visibleSince == 0L && t.lastCheck == 0L && t.forcedUntil == 0L) {
                    st.tracks.remove(id);
                }
            }
        }
        for (int id : motion.keySnapshot()) {
            if (tickCounter - motion.get(id)[3] > 200) {
                motion.remove(id);
            }
        }
        voxels.keySet().removeIf(level -> server.getLevel(level.dimension()) != level);
    }

    /** On shutdown or when turned off everything is shown again: nobody must stay invisible. */
    void showAll() {
        MinecraftServer server = mod.server();
        if (server != null && server.isSameThread()) {
            for (ServerPlayer viewer : server.getPlayerList().getPlayers()) {
                showEverything(viewer);
            }
        }
        viewers.clear();
        waypoints.clear();
    }

    /** Whoever hits you (even from afar, with an arrow) is visible for 3 seconds. */
    void onDamaged(ServerPlayer victim, Entity attacker) {
        if (!enabled || attacker == null || attacker == victim) {
            return;
        }
        ViewerState st = state(victim.getUUID());
        Track t = st.track(attacker.getId());
        t.forcedUntil = Clock.millis() + 3000L;
        t.blockedUntil = 0L;
        show(victim, st, t, attacker);
    }

    void forget(UUID uuid) {
        viewers.remove(uuid);
        waypoints.forget(uuid);
    }

    // =====================================================================
    //  the locator bar
    // =====================================================================

    /** The pairs whose server waypoint packets are dropped (the Connection mixin reads it, any thread). */
    LocatorBarDirection.Filter waypoints() {
        return waypoints;
    }

    /**
     * From the server's waypoint decision (main thread, for every connection at every block change): does the
     * anti-ESP hide {@code target} from {@code viewer}? Constant time: the viewer's state, then the track of that id.
     */
    boolean hides(ServerPlayer viewer, Entity target) {
        if (!enabled) {
            return false;
        }
        ViewerState st = viewers.get(viewer.getUUID());
        if (st == null || st.hiddenCount == 0) {
            return false;
        }
        Track t = st.tracks.get(target.getId());
        return t != null && t.hidden != null;
    }

    private boolean vanishedFor(ServerPlayer viewer, ServerPlayer target) {
        return mod.vanish() != null && mod.vanish().hiddenFrom(viewer, target);
    }

    /** Vanilla's rules for a dot of {@code target} on {@code viewer}'s locator bar, and ours (locatorBar, vanish). */
    private boolean waypointShows(ServerPlayer viewer, ServerPlayer target) {
        return locatorBar && !vanishedFor(viewer, target) && FabricWaypoints.vanillaShows(viewer, target);
    }

    /** The direction of {@code target} as vanilla computes it for {@code viewer}'s locator bar (radians). */
    private static float azimuth(ServerPlayer target, ServerPlayer viewer) {
        return LocatorBarDirection.azimuth(target.getX(), target.getZ(), viewer.getX(), viewer.getZ());
    }

    private LocatorBarDirection.Client client(ServerPlayer viewer, ServerPlayer target) {
        return new LocatorBarDirection.Client() {
            @Override
            public void hideEntity() {
                FabricTracker.update(target, viewer); // the tracker now removes it from the client
                FabricWaypoints.decide(viewer, target); // the server's connection closes: its removal is dropped
            }

            @Override
            public void send(LocatorBarDirection.Op op, float angle) {
                FabricWaypoints.send(viewer, target, op, angle);
            }
        };
    }

    /** On the viewer's turn: the direction of each hidden player, a packet only when it moves to another sector. */
    private void updateWaypoints(ServerPlayer viewer) {
        ViewerState st = viewers.get(viewer.getUUID());
        if (st == null || st.hiddenCount == 0) {
            return;
        }
        st.tracks.forEachValue(t -> {
            if (t.waypoint == null || !(t.hidden instanceof ServerPlayer target)) {
                return;
            }
            LocatorBarDirection.Op op = t.waypoint.next(waypointShows(viewer, target), azimuth(target, viewer),
                    locatorBarStep);
            FabricWaypoints.send(viewer, target, op, t.waypoint.angle());
        });
    }

    /**
     * Vanish: {@code target} has just been hidden from {@code viewer} by the vanish. If the anti-ESP had its
     * direction on the viewer's locator bar, it leaves now; the turn does not send it again while vanished.
     */
    void vanished(ServerPlayer viewer, ServerPlayer target) {
        ViewerState st = viewers.get(viewer.getUUID());
        Track t = st == null ? null : st.tracks.get(target.getId());
        if (t != null && t.hidden != null && t.waypoint != null) {
            FabricWaypoints.send(viewer, target, t.waypoint.release(true), 0.0f);
        }
    }

    /** A player leaves: our direction of them leaves every locator bar that had it, then they are forgotten. */
    void onQuit(ServerPlayer quitting) {
        MinecraftServer server = mod.server();
        if (server != null) {
            for (ServerPlayer viewer : server.getPlayerList().getPlayers()) {
                ViewerState st = viewer == quitting ? null : viewers.get(viewer.getUUID());
                Track t = st == null ? null : st.tracks.get(quitting.getId());
                if (t == null || t.hidden == null) {
                    continue;
                }
                t.hidden = null;
                st.hiddenCount--;
                if (t.waypoint != null) {
                    LocatorBarDirection.release(waypoints, t.waypoint, viewer.getUUID(), quitting.getUUID(),
                            client(viewer, quitting), true);
                }
            }
        }
        forget(quitting.getUUID());
    }

    /** A player changed world: as a target and as a viewer, what we hid is shown (our directions leave at once). */
    void onWorldChange(ServerPlayer moved) {
        MinecraftServer server = mod.server();
        if (server == null) {
            return;
        }
        for (ServerPlayer viewer : server.getPlayerList().getPlayers()) {
            ViewerState st = viewer == moved ? null : viewers.get(viewer.getUUID());
            Track t = st == null ? null : st.tracks.get(moved.getId());
            if (t != null && t.hidden != null) {
                show(viewer, st, t, moved);
            }
        }
        ViewerState own = viewers.get(moved.getUUID());
        if (own != null && own.hiddenCount > 0) {
            List<Track> mine = new ArrayList<>();
            own.tracks.forEachValue(t -> {
                if (t.hidden != null) {
                    mine.add(t);
                }
            });
            for (Track t : mine) {
                show(moved, own, t, t.hidden);
            }
        }
    }

    /**
     * A player respawned: a new entity with the same id and UUID. Whoever had them hidden keeps them hidden (the
     * server's waypoint decision for the new entity is already left out by the id), now following the new entity.
     */
    void onRespawn(ServerPlayer oldPlayer, ServerPlayer newPlayer) {
        for (ViewerState st : viewers.values()) {
            Track t = st.tracks.get(newPlayer.getId());
            if (t != null && t.hidden == oldPlayer) {
                t.hidden = newPlayer;
            }
        }
    }
}
