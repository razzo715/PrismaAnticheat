package dev.prisma.ac.esp;

import dev.prisma.ac.PrismaPlugin;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.TileState;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.world.ChunkUnloadEvent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * v9: ANTI-XRAY (block anti-ESP) on Bukkit: the worlds, the block events and the sending of real blocks and
 * chunks. The packet rewriting is {@link AntiXrayCore}. Works on Spigot and Paper: only Bukkit and PacketEvents
 * APIs.
 */
public final class AntiXrayService extends AntiXrayCore<World> implements Listener {

    private final PrismaPlugin plugin;

    public AntiXrayService(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    public void load(FileConfiguration config) {
        load(new dev.prisma.ac.compat.BukkitConfigView(config));
    }

    @Override
    protected boolean occluding(String name) {
        Material m = Material.matchMaterial(name);
        if (m == null || !m.isBlock()) {
            return BlockTable.Heuristics.occluding(name);
        }
        return m.isOccluding();
    }

    // =====================================================================
    //  the platform's side
    // =====================================================================

    @Override
    protected String worldName(World world) {
        return world.getName();
    }

    @Override
    protected boolean chunkLoaded(World world, int cx, int cz) {
        return world.isChunkLoaded(cx, cz);
    }

    @Override
    protected String blockName(World world, int x, int y, int z) {
        return world.getBlockAt(x, y, z).getType().name();
    }

    @Override
    protected List<Object[]> playersIn(World world) {
        List<Object[]> out = new ArrayList<>();
        for (Player player : world.getPlayers()) {
            Location loc = player.getLocation();
            out.add(new Object[]{player.getUniqueId(), loc.getBlockX(), loc.getBlockZ()});
        }
        return out;
    }

    @Override
    protected int viewDistance() {
        return Bukkit.getViewDistance();
    }

    @Override
    protected void sendReal(World world, UUID uuid, List<int[]> blocks) {
        Player player = Bukkit.getPlayer(uuid);
        if (player == null) {
            return;
        }
        List<BlockState> states = new ArrayList<>(blocks.size());
        List<TileState> tiles = new ArrayList<>();
        for (int[] b : blocks) {
            BlockState state = world.getBlockAt(b[0], b[1], b[2]).getState();
            states.add(state);
            if (b[3] != 0 && state instanceof TileState) {
                tiles.add((TileState) state);
            }
        }
        player.sendBlockChanges(states);
        for (TileState tile : tiles) {
            player.sendBlockUpdate(tile.getLocation(), tile);
        }
    }

    @Override
    protected void resendChunk(World world, int cx, int cz) {
        world.refreshChunk(cx, cz);
    }

    @Override
    protected World worldOf(UUID uuid) {
        Player player = Bukkit.getPlayer(uuid);
        return player == null ? null : player.getWorld();
    }

    @Override
    protected int[] blockOf(UUID uuid) {
        Player player = Bukkit.getPlayer(uuid);
        return player == null ? null : new int[]{player.getLocation().getBlockX(), player.getLocation().getBlockZ()};
    }

    @Override
    protected boolean mainThread() {
        return Bukkit.isPrimaryThread();
    }

    // =====================================================================
    //  main thread: worlds and blocks that change
    // =====================================================================

    private static int env(World w) {
        switch (w.getEnvironment()) {
            case NETHER:
                return 1;
            case THE_END:
                return 2;
            default:
                return 0;
        }
    }

    private void track(Player player) {
        World w = player.getWorld();
        track(player.getUniqueId(), w.getName(), env(w));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        track(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorld(PlayerChangedWorldEvent event) {
        track(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        World w = event.getRespawnLocation().getWorld();
        if (w != null) {
            track(event.getPlayer().getUniqueId(), w.getName(), env(w));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        quit(event.getPlayer().getUniqueId());
    }

    /** Players already online at startup (reload): their world must be registered. */
    public void trackOnline() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            track(player);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldUnload(org.bukkit.event.world.WorldUnloadEvent event) {
        worldUnloaded(event.getWorld().getName());
    }

    /** A block placed on the border of a chunk changes the border (from "sees" to "covers"). */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(org.bukkit.event.block.BlockPlaceEvent event) {
        Block b = event.getBlockPlaced();
        placed(b.getWorld().getName(), b.getX(), b.getY(), b.getZ(), b.getType().name());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        chunkUnloaded(event.getWorld().getName(), event.getChunk().getX(), event.getChunk().getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        changed(event.getBlock().getWorld(), List.of(event.getBlock()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        changed(event.getBlock().getWorld(), event.blockList());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        changed(event.getLocation().getWorld(), event.blockList());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBurn(BlockBurnEvent event) {
        changed(event.getBlock().getWorld(), List.of(event.getBlock()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFall(EntityChangeBlockEvent event) {
        changed(event.getBlock().getWorld(), List.of(event.getBlock()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        List<Block> all = new ArrayList<>(event.getBlocks());
        for (Block b : event.getBlocks()) {
            all.add(b.getRelative(event.getDirection()));
        }
        all.add(event.getBlock().getRelative(event.getDirection()));
        changed(event.getBlock().getWorld(), all);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        List<Block> all = new ArrayList<>(event.getBlocks());
        for (Block b : event.getBlocks()) {
            all.add(b.getRelative(event.getDirection()));
        }
        all.add(event.getBlock().getRelative(event.getDirection()));
        changed(event.getBlock().getWorld(), all);
    }

    private void changed(World world, Collection<Block> blocks) {
        List<int[]> positions = new ArrayList<>(blocks.size());
        for (Block b : blocks) {
            positions.add(new int[]{b.getX(), b.getY(), b.getZ()});
        }
        changed(world, positions);
    }

    // =====================================================================
    //  "hidden below the deepslate": every player's floor
    // =====================================================================

    /** A player's floor at {@code at}; NONE = nothing to hide. */
    private int computeFloor(Player player, Location at, double extra) {
        World world = at.getWorld();
        if (world == null) {
            return DepthMask.NONE;
        }
        boolean seesAll = player.getGameMode() == GameMode.SPECTATOR || player.hasPermission("prisma.xray.bypass");
        return computeFloor(world.getName(), world.getEnvironment() == World.Environment.NORMAL,
                world.getMinHeight(), at.getY(), seesAll, extra);
    }

    /**
     * Updates a player's floor (main thread, every 2 ticks).
     * {@code extra}: extra margin blocks (falling fast).
     */
    public void updateFloor(Player player, double extra) {
        if (!isActive()) {
            return;
        }
        Location at = player.getLocation();
        applyFloor(player.getUniqueId(), player.getWorld(), computeFloor(player, at, extra), at.getBlockX(),
                at.getBlockZ());
    }

    public void updateFloor(Player player) {
        updateFloor(player, 0.0);
    }

    /**
     * The floor for position {@code at}, without resending anything
     * (join, teleport: the destination chunks have yet to
     * go out). @return the previous floor.
     */
    public int setFloorSilently(Player player, Location at) {
        return applyFloorSilently(player.getUniqueId(), computeFloor(player, at, 0.0));
    }

    public int getFloor(Player player) {
        return getFloor(player.getUniqueId());
    }

    /**
     * The floor dropped suddenly (teleport within the same
     * world): the old chunks around the arrival point are resent right away,
     * the nearest ones even before the teleport goes out.
     */
    public void refreshNear(Player player, Location center) {
        refreshNear(player.getUniqueId(), center.getWorld(), center.getBlockX(), center.getBlockZ());
    }
}
