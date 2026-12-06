package dev.prisma.ac.esp;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.chunk.TileEntity;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockAction;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockEntityData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChunkData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerMultiBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUnloadChunk;
import dev.prisma.ac.platform.ConfigView;
import dev.prisma.ac.platform.Platform;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ANTI-XRAY (block anti-ESP), the platform-independent part. Ores, containers, spawners and rare blocks
 * that the client cannot see are simply never sent to it.
 *
 * <h3>Where it works</h3>
 * <ul>
 *   <li><b>network thread</b>: rewrites every chunk before it goes out
 *       ({@link ChunkObfuscator}); blocks the animations (chests opening,
 *       spawners spinning) and the data of hidden block entities; when
 *       the neighbouring chunk arrives it reveals the border blocks left
 *       pending;</li>
 *   <li><b>main thread</b>: when a block changes (broken, exploded, pushed
 *       by a piston, burnt, fallen) it sends the real state of the six
 *       neighbours to whoever sees that chunk: that is the moment they become visible.</li>
 * </ul>
 * The server side (worlds, players, block events, sending real blocks and chunks) is in the subclasses:
 * {@link AntiXrayService} on Bukkit, the Fabric mod's own on Fabric.
 *
 * @param <W> the platform's world
 */
public abstract class AntiXrayCore<W> {

    private final EdgeCache edges = new EdgeCache();
    private final Map<UUID, Viewer> viewers = new ConcurrentHashMap<>();
    private volatile BlockTable table;
    private volatile boolean enabled;
    private volatile boolean fake;
    private volatile double density;
    private volatile int maxY;
    private volatile Set<String> worlds = Set.of();
    private volatile Set<String> disabledWorlds = Set.of();
    private volatile boolean errorLogged;
    private final long salt = new java.util.Random().nextLong();

    // --- "hidden below the deepslate" (DepthMask) ---
    private volatile boolean depthEnabled;
    private volatile int depthLayerY = 0;
    private volatile int depthBelow = 24;
    private volatile int depthRefreshRadius = 3;
    /** fake ores for the mask rock (built with the table) */
    private volatile DepthMask.Palette depthPalette;
    /** every load() has its own number: an old table that finished late is not installed */
    private final java.util.concurrent.atomic.AtomicInteger generation = new java.util.concurrent.atomic.AtomicInteger();

    /** Per-player state. */
    static final class Viewer {
        volatile String world;
        volatile int env;
        /** below this height only fake rock is sent (DepthMask.NONE = none) */
        volatile int floor = DepthMask.NONE;
        /** the floor has dropped: there may be chunks sent with a mask that is too high */
        volatile boolean mayBeStale;
        volatile long floorChangedAt;
        volatile long lastFarScan;
        /** sent chunks: key -> state (network thread only). */
        final Map<Long, ChunkState> chunks = new ConcurrentHashMap<>();
    }

    /** What was hidden in a sent chunk. */
    static final class ChunkState {
        final Map<Long, Integer> pending = new HashMap<>();
        final Map<Long, Object[]> removedTiles = new HashMap<>();
        final Set<Long> hiddenSpecial = new HashSet<>();
        /** sections sent as fake rock (DepthMask), also read by the main thread */
        volatile long maskedBits;
        volatile int maskedTop = DepthMask.NONE;
        volatile int minY;
        /** when a resend was requested (0 = never) */
        volatile long refreshAt;

        boolean masked(int y) {
            return DepthMask.isMasked(maskedBits, minY, y);
        }
    }

    // =====================================================================
    //  configuration
    // =====================================================================

    public void load(ConfigView config) {
        String p = "antiEsp.blocks.";
        boolean wasMasking = this.enabled && this.depthEnabled;
        int gen = generation.incrementAndGet();
        this.enabled = config.getBoolean(p + "enabled", true);
        // Only the fake-ores mode: the "hide" one was removed
        // (the user asked for it). The mode key, if present, is ignored.
        this.fake = true;
        this.density = Math.max(0.0, Math.min(0.5, config.getDouble(p + "fake.density", 0.06)));
        this.depthEnabled = config.getBoolean(p + "depth.enabled", true);
        this.depthLayerY = config.getInt(p + "depth.layerY", 0);
        this.depthBelow = Math.max(8, config.getInt(p + "depth.below", 24));
        this.depthRefreshRadius = Math.max(1, Math.min(8, config.getInt(p + "depth.refreshRadius", 3)));
        this.maxY = config.getInt(p + "fake.maxY", 64);
        this.worlds = new HashSet<>(config.getStringList(p + "worlds"));
        this.disabledWorlds = new HashSet<>(config.getStringList(p + "disabledWorlds"));
        if (wasMasking && !(enabled && depthEnabled)) {
            // off: whoever received fake rock now receives the real one
            boolean clear = !enabled;
            Platform.get().runSync(() -> refreshAllMasked(clear));
        }
        if (!enabled) {
            this.table = null;
            this.depthPalette = null;
            return;
        }
        List<String> ores = config.getBoolean(p + "hideOres", true) ? config.getStringList(p + "ores") : List.of();
        List<String> containers = config.getBoolean(p + "hideContainers", true)
                ? config.getStringList(p + "containers") : List.of();
        List<String> rare = config.getBoolean(p + "hideRare", true) ? config.getStringList(p + "rare") : List.of();
        List<String> fakes = config.getStringList(p + "fake.blocks");
        // The table is built off the main thread (~1 s): until
        // then the chunks go out normally (at startup nobody is online).
        Platform.get().runAsync(() -> {
            try {
                ClientVersion version = PacketEvents.getAPI().getServerManager().getVersion().toClientVersion();
                long start = System.nanoTime();
                BlockTable built = BlockTable.build(version, this::occluding, ores, containers, rare, fakes);
                DepthMask.Palette palette = DepthMask.palette(version, fakes);
                if (generation.get() != gen) {
                    return; // meanwhile the config changed again
                }
                this.depthPalette = palette;
                this.table = built;
                Platform.get().logger().info(dev.prisma.ac.gui.Lang.t("Anti-xray pronto: ", "Anti-xray ready: ") + built.size() + dev.prisma.ac.gui.Lang.t(" stati di blocco, minerali finti ", " block states, fake ores ")
                        + Math.round(density * 100) + "%" + (depthEnabled ? dev.prisma.ac.gui.Lang.t(", sotto il deepslate non si vede", ", nothing below deepslate is visible") : "")
                        + " (" + (System.nanoTime() - start) / 1_000_000 + " ms)");
            } catch (Throwable error) {
                if (generation.get() != gen) {
                    return;
                }
                Platform.get().logger().warning(dev.prisma.ac.gui.Lang.t("Anti-xray disattivato: tabella dei blocchi non costruita (", "Anti-xray disabled: block table not built (")
                        + error + ")");
                this.table = null;
            }
        });
    }

    /** Does the block with this (Bukkit-style) name hide what is behind it? */
    protected abstract boolean occluding(String name);

    public boolean isActive() {
        return enabled && table != null;
    }

    private boolean worldEnabled(String world) {
        if (world == null) {
            return true;
        }
        if (disabledWorlds.contains(world)) {
            return false;
        }
        return worlds.isEmpty() || worlds.contains(world);
    }

    private Viewer viewer(UUID uuid) {
        return viewers.computeIfAbsent(uuid, u -> new Viewer());
    }

    private static long chunkKey(int cx, int cz) {
        return ((long) cx << 32) ^ (cz & 0xFFFFFFFFL);
    }

    // =====================================================================
    //  network thread
    // =====================================================================

    /** To be called for every outgoing packet. */
    public void onPacketSend(PacketSendEvent event, UUID uuid) {
        BlockTable t = this.table;
        if (!enabled || t == null) {
            return;
        }
        try {
            com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon type = event.getPacketType();
            if (type == com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Server.CHUNK_DATA) {
                onChunk(event, uuid, t);
            } else if (type == com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Server.UNLOAD_CHUNK) {
                WrapperPlayServerUnloadChunk w = new WrapperPlayServerUnloadChunk(event);
                viewer(uuid).chunks.remove(chunkKey(w.getChunkX(), w.getChunkZ()));
            } else if (type == com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Server.BLOCK_ACTION) {
                WrapperPlayServerBlockAction w = new WrapperPlayServerBlockAction(event);
                Vector3i pos = w.getBlockPosition();
                if (isHiddenSpecial(uuid, pos.getX(), pos.getY(), pos.getZ())
                        || maskedAt(uuid, pos.getX(), pos.getY(), pos.getZ())) {
                    event.setCancelled(true); // chest opening, spawner spinning
                }
            } else if (type == com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Server.BLOCK_ENTITY_DATA) {
                WrapperPlayServerBlockEntityData w = new WrapperPlayServerBlockEntityData(event);
                Vector3i pos = w.getPosition();
                ChunkState st = stateAt(uuid, pos.getX(), pos.getZ());
                long k = ChunkObfuscator.key(pos.getX(), pos.getY(), pos.getZ());
                if (st != null && st.hiddenSpecial.contains(k)) {
                    st.removedTiles.put(k, new Object[]{w.getType(), w.getNBT()});
                    event.setCancelled(true);
                } else if (st != null && st.masked(pos.getY())) {
                    event.setCancelled(true); // below the floor: for the client it is rock
                }
            } else if (type == com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Server.BLOCK_CHANGE) {
                WrapperPlayServerBlockChange w = new WrapperPlayServerBlockChange(event);
                Vector3i pos = w.getBlockPosition();
                if (maskedAt(uuid, pos.getX(), pos.getY(), pos.getZ())) {
                    // a block that changes below the floor (someone digging
                    // down there): for this client there is rock there, it stays rock
                    event.setCancelled(true);
                } else {
                    forget(uuid, pos.getX(), pos.getY(), pos.getZ());
                }
            } else if (type == com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Server.MULTI_BLOCK_CHANGE) {
                WrapperPlayServerMultiBlockChange w = new WrapperPlayServerMultiBlockChange(event);
                WrapperPlayServerMultiBlockChange.EncodedBlock[] blocks = w.getBlocks();
                // all the blocks of the packet are in the same section
                if (blocks.length > 0 && maskedAt(uuid, blocks[0].getX(), blocks[0].getY(), blocks[0].getZ())) {
                    event.setCancelled(true);
                } else {
                    for (WrapperPlayServerMultiBlockChange.EncodedBlock b : blocks) {
                        forget(uuid, b.getX(), b.getY(), b.getZ());
                    }
                }
            } else if (type == com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Server.RESPAWN
                    || type == com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Server.JOIN_GAME) {
                // world change: the client discards all its chunks
                viewer(uuid).chunks.clear();
            }
        } catch (Throwable error) {
            if (!errorLogged) {
                errorLogged = true;
                Platform.get().logger().warning(dev.prisma.ac.gui.Lang.t("Anti-xray: errore su un pacchetto (", "Anti-xray: error on a packet (") + error
                        + dev.prisma.ac.gui.Lang.t("). Il pacchetto parte com'e'; il messaggio non si ripete.", "). The packet is sent as is; this message will not repeat."));
            }
        }
    }

    private void onChunk(PacketSendEvent event, UUID uuid, BlockTable t) {
        Viewer v = viewer(uuid);
        String world = v.world;
        if (!worldEnabled(world)) {
            return;
        }
        User user = event.getUser();
        WrapperPlayServerChunkData wrapper = new WrapperPlayServerChunkData(event);
        Column column = wrapper.getColumn();
        if (column == null) {
            return;
        }
        BaseChunk[] sections = column.getChunks();
        if (sections == null || sections.length == 0) {
            return;
        }
        int minY = user.getMinWorldHeight();
        int cx = column.getX();
        int cz = column.getZ();
        ChunkObfuscator.Settings s = new ChunkObfuscator.Settings();
        s.fake = fake;
        s.density = density;
        s.maxY = maxY;
        s.env = v.env;
        s.salt = salt;
        // This player's floor: the sections entirely below it are not
        // processed (DepthMask replaces them), but their shared borders
        // stay the real ones.
        int floor = v.floor;
        boolean depth = depthEnabled && v.env == 0 && floor != DepthMask.NONE && floor > minY;
        ChunkObfuscator.Result r = ChunkObfuscator.process(sections, minY, cx, cz, column.getTileEntities(), t,
                edges.around(world, cx, cz), s, depth ? floor : Integer.MIN_VALUE);
        edges.put(world, cx, cz, minY, r.edges);

        // Below the floor: solid rock and fake ores.
        boolean masked = false;
        DepthMask.Result m = null;
        if (depth) {
            m = DepthMask.apply(sections, minY, cx, cz, floor, column.getTileEntities(), t, s, depthPalette);
            if (m.maskedSections > 0) {
                masked = true;
                long bits = m.maskedBits;
                // what was below the floor must never be "revealed"
                r.pending.removeIf(p -> DepthMask.isMasked(bits, minY, ChunkObfuscator.keyY(p[0])));
                java.util.Set<TileEntity> already = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                already.addAll(r.removedTiles);
                int bx = cx << 4;
                int bz = cz << 4;
                for (TileEntity tile : m.removedTiles) {
                    if (already.add(tile)) {
                        r.removedTiles.add(tile);
                    }
                    r.hiddenSpecial.add(ChunkObfuscator.key(bx + tile.getX(), tile.getY(), bz + tile.getZ()));
                }
                r.modified = true;
            }
        }

        ChunkState st = new ChunkState();
        st.minY = minY;
        if (masked) {
            st.maskedBits = m.maskedBits;
            st.maskedTop = m.maskedTop;
        }
        for (long[] p : r.pending) {
            st.pending.put(p[0], (int) p[1]);
        }
        st.hiddenSpecial.addAll(r.hiddenSpecial);
        int baseX = cx << 4;
        int baseZ = cz << 4;
        for (TileEntity tile : r.removedTiles) {
            long k = ChunkObfuscator.key(baseX + tile.getX(), tile.getY(), baseZ + tile.getZ());
            st.removedTiles.put(k, new Object[]{tile.getType(), tile.getNBT()});
        }
        if (r.modified) {
            if (!r.removedTiles.isEmpty() || masked) {
                TileEntity[] kept = ChunkObfuscator.withoutRemoved(column.getTileEntities(), r.removedTiles);
                Column replaced = column.getHeightmaps() != null
                        ? new Column(cx, cz, column.isFullChunk(), sections, kept, column.getHeightmaps())
                        : new Column(cx, cz, column.isFullChunk(), sections, kept, column.getHeightMaps());
                wrapper.setColumn(replaced);
            }
            event.markForReEncode(true);
        }
        v.chunks.put(chunkKey(cx, cz), st);

        // Now the borders of this chunk are known: the pending blocks of the
        // four neighbouring chunks that face this one can be decided.
        List<Object[]> reveals = resolvePending(v, world, cx, cz, user);
        if (!reveals.isEmpty()) {
            event.getTasksAfterSend().add(() -> sendReveals(user, reveals));
        }
    }

    private List<Object[]> resolvePending(Viewer v, String world, int cx, int cz, User user) {
        List<Object[]> out = new ArrayList<>();
        int[][] around = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}};
        for (int[] d : around) {
            ChunkState ns = v.chunks.get(chunkKey(cx + d[0], cz + d[1]));
            if (ns == null || ns.pending.isEmpty()) {
                continue;
            }
            java.util.Iterator<Map.Entry<Long, Integer>> it = ns.pending.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Long, Integer> e = it.next();
                long k = e.getKey();
                int x = ChunkObfuscator.keyX(k);
                int y = ChunkObfuscator.keyY(k);
                int z = ChunkObfuscator.keyZ(k);
                boolean visible = false;
                boolean unknown = false;
                int[][] side = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
                for (int[] sd : side) {
                    int nx = x + sd[0];
                    int nz = z + sd[1];
                    if ((nx >> 4) == (x >> 4) && (nz >> 4) == (z >> 4)) {
                        continue; // same chunk: already decided
                    }
                    int c = edges.covering(world, nx, y, nz);
                    if (c == ChunkObfuscator.VISIBLE) {
                        visible = true;
                    } else if (c == ChunkObfuscator.UNKNOWN) {
                        unknown = true;
                    }
                }
                if (visible) {
                    it.remove();
                    ns.hiddenSpecial.remove(k);
                    Object[] tile = ns.removedTiles.remove(k);
                    out.add(new Object[]{k, e.getValue(), tile});
                } else if (!unknown) {
                    it.remove(); // really covered: stays hidden
                }
            }
        }
        return out;
    }

    private static void sendReveals(User user, List<Object[]> reveals) {
        for (Object[] r : reveals) {
            long k = (long) r[0];
            Vector3i pos = new Vector3i(ChunkObfuscator.keyX(k), ChunkObfuscator.keyY(k), ChunkObfuscator.keyZ(k));
            user.sendPacketSilently(new WrapperPlayServerBlockChange(pos, (int) r[1]));
            if (r[2] != null) {
                Object[] tile = (Object[]) r[2];
                NBTCompound nbt = (NBTCompound) tile[1];
                // v10.0.1: in the chunk packet vanilla sends the data of an
                // empty block entity (chest, barrel, empty spawner...) as
                // "nothing" (null): the client creates it by itself with the block. The
                // BLOCK_ENTITY_DATA packet instead REQUIRES a compound: a null
                // became an END tag and the 1.21 client disconnected
                // ("Failed to decode packet 'clientbound/minecraft:block_entity_data'").
                // Without data there is no need to send anything, as vanilla does.
                if (nbt == null) {
                    continue;
                }
                com.github.retrooper.packetevents.protocol.world.blockentity.BlockEntityType type =
                        com.github.retrooper.packetevents.protocol.world.blockentity.BlockEntityTypes.getById(
                                PacketEvents.getAPI().getServerManager().getVersion().toClientVersion(), (int) tile[0]);
                if (type == null) {
                    continue; // type unknown to PacketEvents: better nothing than a wrong packet
                }
                user.sendPacketSilently(new WrapperPlayServerBlockEntityData(pos, type, nbt));
            }
        }
    }

    private ChunkState stateAt(UUID uuid, int x, int z) {
        Viewer v = viewers.get(uuid);
        return v == null ? null : v.chunks.get(chunkKey(x >> 4, z >> 4));
    }

    /** For this client, is that point fake rock (below its floor)? */
    private boolean maskedAt(UUID uuid, int x, int y, int z) {
        ChunkState st = stateAt(uuid, x, z);
        return st != null && st.masked(y);
    }

    private boolean isHiddenSpecial(UUID uuid, int x, int y, int z) {
        ChunkState st = stateAt(uuid, x, z);
        return st != null && st.hiddenSpecial.contains(ChunkObfuscator.key(x, y, z));
    }

    /** The client receives the real state of that block: it is no longer hidden. */
    private void forget(UUID uuid, int x, int y, int z) {
        ChunkState st = stateAt(uuid, x, z);
        if (st == null) {
            return;
        }
        long k = ChunkObfuscator.key(x, y, z);
        st.hiddenSpecial.remove(k);
        st.pending.remove(k);
        st.removedTiles.remove(k);
    }


    // =====================================================================
    //  main thread: the platform's side
    // =====================================================================

    /** The world's name (the {@code worlds} and {@code disabledWorlds} lists use it). */
    protected abstract String worldName(W world);

    protected abstract boolean chunkLoaded(W world, int cx, int cz);

    /** Bukkit-style name of the block (Material name). */
    protected abstract String blockName(W world, int x, int y, int z);

    /** The players in that world: {uuid, block x, block z} each. */
    protected abstract List<Object[]> playersIn(W world);

    /** Server view distance in chunks. */
    protected abstract int viewDistance();

    /** Sends a player the real states of these blocks ({x, y, z, 1 if its block entity too}). */
    protected abstract void sendReal(W world, UUID player, List<int[]> blocks);

    /** Resends a chunk to everyone who sees it (it is rewritten again on the way out). */
    protected abstract void resendChunk(W world, int cx, int cz);

    /** The world of an online player, null if not online. */
    protected abstract W worldOf(UUID player);

    /** The block x and z of an online player. */
    protected abstract int[] blockOf(UUID player);

    /** Is this the server's main thread? */
    protected abstract boolean mainThread();

    // =====================================================================
    //  main thread: worlds and blocks that change
    // =====================================================================

    /** The player's world: env 0 overworld, 1 nether, 2 end. */
    public void track(UUID player, String world, int env) {
        Viewer v = viewer(player);
        v.world = world;
        v.env = env;
    }

    public void quit(UUID player) {
        viewers.remove(player);
    }

    public void worldUnloaded(String world) {
        edges.clearWorld(world);
    }

    public void chunkUnloaded(String world, int cx, int cz) {
        edges.remove(world, cx, cz);
    }

    /** A block placed on the border of a chunk changes the border (from "sees" to "covers"). */
    public void placed(String world, int x, int y, int z, String name) {
        BlockTable t = this.table;
        int lx = x & 15;
        int lz = z & 15;
        if (t == null || (lx != 0 && lx != 15 && lz != 0 && lz != 15)) {
            return;
        }
        byte f = t.flagsByName(name);
        edges.update(world, x, y, z, (f & (BlockTable.OCCLUDING | BlockTable.HIDE)) != 0);
    }

    /** Does a block with this name cover its neighbours (solid, or hidden itself)? */
    public boolean covers(String name) {
        BlockTable t = this.table;
        return t != null && (t.flagsByName(name) & (BlockTable.OCCLUDING | BlockTable.HIDE)) != 0;
    }

    /**
     * Some blocks are changing: on the next tick (when the change is done)
     * the real states of the neighbours are sent to whoever sees those chunks.
     */
    public void changed(W world, List<int[]> positions) {
        if (!isActive() || world == null || positions.isEmpty() || !worldEnabled(worldName(world))) {
            return;
        }
        Platform.get().runSync(() -> reveal(world, positions));
    }

    private void reveal(W world, List<int[]> changed) {
        BlockTable t = this.table;
        if (t == null) {
            return;
        }
        String name = worldName(world);
        Set<Long> seen = new HashSet<>();
        List<int[]> states = new ArrayList<>();
        int[][] faces = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
        for (int[] c : changed) {
            if (!chunkLoaded(world, c[0] >> 4, c[2] >> 4)) {
                continue;
            }
            byte changedFlags = t.flagsByName(blockName(world, c[0], c[1], c[2]));
            boolean nowCovers = (changedFlags & (BlockTable.OCCLUDING | BlockTable.HIDE)) != 0;
            edges.update(name, c[0], c[1], c[2], nowCovers);
            if (nowCovers) {
                continue; // in place of the block there is another solid one: nothing becomes visible
            }
            for (int[] f : faces) {
                int x = c[0] + f[0];
                int y = c[1] + f[1];
                int z = c[2] + f[2];
                if (!seen.add(ChunkObfuscator.key(x, y, z)) || !chunkLoaded(world, x >> 4, z >> 4)) {
                    continue;
                }
                byte fl = t.flagsByName(blockName(world, x, y, z));
                boolean hideable = (fl & BlockTable.HIDE) != 0;
                if (!hideable && !(fake && (fl & BlockTable.BASE) != 0)) {
                    continue;
                }
                states.add(new int[]{x, y, z, hideable ? 1 : 0});
            }
        }
        if (states.isEmpty()) {
            return;
        }
        int view = viewDistance() + 1;
        for (Object[] p : playersIn(world)) {
            UUID uuid = (UUID) p[0];
            int pcx = (int) p[1] >> 4;
            int pcz = (int) p[2] >> 4;
            Viewer pv = viewers.get(uuid);
            int floor = pv == null || !depthEnabled ? DepthMask.NONE : pv.floor;
            List<int[]> mine = new ArrayList<>();
            for (int[] s : states) {
                if (Math.abs((s[0] >> 4) - pcx) <= view && Math.abs((s[2] >> 4) - pcz) <= view
                        && (floor == DepthMask.NONE || s[1] >= floor)) {
                    mine.add(s);
                }
            }
            if (mine.isEmpty()) {
                continue;
            }
            try {
                sendReal(world, uuid, mine);
            } catch (Throwable error) {
                if (!errorLogged) {
                    errorLogged = true;
                    Platform.get().logger().warning(dev.prisma.ac.gui.Lang.t("Anti-xray: rivelazione non riuscita (", "Anti-xray: reveal failed (") + error + ")");
                }
            }
        }
    }

    public int cachedChunks() {
        return edges.size();
    }

    // =====================================================================
    //  "hidden below the deepslate": every player's floor
    // =====================================================================

    /**
     * A player's floor at height {@code y}; NONE = nothing to hide.
     *
     * @param overworld the world is an overworld (the deepslate layer exists only there)
     * @param seesAll   spectators pass through walls; whoever has the permission sees everything
     */
    protected int computeFloor(String world, boolean overworld, int minHeight, double y, boolean seesAll,
                               double extra) {
        if (!depthEnabled || world == null || !overworld || !worldEnabled(world) || seesAll) {
            return DepthMask.NONE;
        }
        int floor = DepthMask.floorFor(y, depthLayerY, depthBelow, extra);
        return floor <= minHeight ? DepthMask.NONE : floor;
    }

    /** New floor; if it dropped, marks that some sent chunk may be "old". */
    private void setFloor(Viewer v, int next) {
        int previous = v.floor;
        if (next == previous) {
            return;
        }
        v.floor = next;
        v.floorChangedAt = System.currentTimeMillis();
        if (previous != DepthMask.NONE && (next == DepthMask.NONE || next < previous)) {
            v.mayBeStale = true;
        }
    }

    /**
     * Sets a player's floor (main thread, every 2 ticks).
     *
     * Only the "old" chunks are resent (sent with a mask higher than
     * the current floor): the nearby ones right away, then, when the
     * player stops at a height, gradually the distant ones too. Whoever
     * goes back up causes no resend: chunks already sent stay real.
     */
    protected void applyFloor(UUID player, W world, int next, int blockX, int blockZ) {
        Viewer v = viewer(player);
        setFloor(v, next);
        if (!v.mayBeStale) {
            return;
        }
        refreshStale(world, v, next, blockX, blockZ, depthRefreshRadius, Integer.MAX_VALUE);
        long now = System.currentTimeMillis();
        if (now - v.floorChangedAt > 3000L && now - v.lastFarScan > 1000L) {
            v.lastFarScan = now;
            int stale = refreshStale(world, v, next, blockX, blockZ,
                    Math.max(depthRefreshRadius, viewDistance() + 1), 16);
            if (stale == 0) {
                v.mayBeStale = false;
            }
        }
    }

    /** Sets the floor without resending anything. @return the previous floor. */
    protected int applyFloorSilently(UUID player, int floor) {
        Viewer v = viewer(player);
        int previous = v.floor;
        setFloor(v, floor);
        return previous;
    }

    public int getFloor(UUID player) {
        Viewer v = viewers.get(player);
        return v == null ? DepthMask.NONE : v.floor;
    }

    /**
     * The floor dropped suddenly (teleport within the same
     * world): the old chunks around the arrival point are resent right away,
     * the nearest ones even before the teleport goes out.
     */
    protected void refreshNear(UUID player, W world, int blockX, int blockZ) {
        Viewer v = viewers.get(player);
        if (isActive() && v != null && world != null) {
            refreshStale(world, v, v.floor, blockX, blockZ, depthRefreshRadius, Integer.MAX_VALUE);
        }
    }

    private static boolean stale(ChunkState st, int floor) {
        int top = st.maskedTop;
        return top != DepthMask.NONE && (floor == DepthMask.NONE || top > floor);
    }

    /**
     * Resends (at most {@code limit}) the old chunks within {@code radius}.
     * @return how many old chunks there are (including those already requested)
     */
    private int refreshStale(W world, Viewer v, int floor, int blockX, int blockZ, int radius, int limit) {
        long now = System.currentTimeMillis();
        int pcx = blockX >> 4;
        int pcz = blockZ >> 4;
        int stale = 0;
        List<int[]> todo = new ArrayList<>();
        List<ChunkState> states = new ArrayList<>();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                ChunkState st = v.chunks.get(chunkKey(pcx + dx, pcz + dz));
                if (st == null || !stale(st, floor)) {
                    continue;
                }
                stale++;
                if (now - st.refreshAt < 5000L) {
                    continue; // already requested: it is on its way
                }
                todo.add(new int[]{pcx + dx, pcz + dz, dx * dx + dz * dz, states.size()});
                states.add(st);
            }
        }
        if (todo.isEmpty()) {
            return stale;
        }
        todo.sort((a, b) -> Integer.compare(a[2], b[2]));
        if (todo.size() > limit) {
            todo = new ArrayList<>(todo.subList(0, limit));
        }
        for (int[] c : todo) {
            states.get(c[3]).refreshAt = now;
        }
        schedule(world, todo);
        return stale;
    }

    /**
     * The mask was turned off: all chunks sent with fake rock
     * are resent real. {@code clear}: anti-xray is turned off entirely, the
     * chunk state is no longer needed.
     */
    private void refreshAllMasked(boolean clear) {
        for (Map.Entry<UUID, Viewer> entry : viewers.entrySet()) {
            W world = worldOf(entry.getKey());
            int[] at = blockOf(entry.getKey());
            if (world == null || at == null) {
                continue;
            }
            Viewer v = entry.getValue();
            int pcx = at[0] >> 4;
            int pcz = at[1] >> 4;
            List<int[]> todo = new ArrayList<>();
            for (Map.Entry<Long, ChunkState> e : v.chunks.entrySet()) {
                if (e.getValue().maskedTop == DepthMask.NONE) {
                    continue;
                }
                long key = e.getKey();
                int x = (int) (key >> 32);
                int z = (int) key;
                todo.add(new int[]{x, z, (x - pcx) * (x - pcx) + (z - pcz) * (z - pcz)});
            }
            if (clear) {
                v.chunks.clear();
            }
            v.mayBeStale = false;
            v.floor = DepthMask.NONE;
            todo.sort((a, b) -> Integer.compare(a[2], b[2]));
            schedule(world, todo);
        }
    }

    /** Resends the chunks of the list (already sorted): the first 12 right away, then 12 per tick. */
    private void schedule(W world, List<int[]> chunks) {
        int perTick = 12;
        for (int i = 0; i < chunks.size(); i += perTick) {
            List<int[]> batch = new ArrayList<>(chunks.subList(i, Math.min(chunks.size(), i + perTick)));
            Runnable send = () -> {
                for (int[] c : batch) {
                    if (chunkLoaded(world, c[0], c[1])) {
                        try {
                            resendChunk(world, c[0], c[1]);
                        } catch (Throwable ignored) {
                            // some versions do not allow it: on the next load it arrives real
                        }
                    }
                }
            };
            if (i == 0 && mainThread()) {
                send.run();
            } else {
                runLater(send, i / perTick);
            }
        }
    }

    /** Runs the task after this many ticks (0 = the next one). */
    private static void runLater(Runnable task, int ticks) {
        if (ticks <= 1) {
            Platform.get().runSync(task);
        } else {
            Platform.get().runSync(() -> runLater(task, ticks - 1));
        }
    }

    public boolean isDepthEnabled() {
        return depthEnabled;
    }
}
