package dev.prisma.ac.fabric;

import dev.prisma.ac.esp.AntiXrayCore;
import dev.prisma.ac.esp.BlockTable;
import dev.prisma.ac.esp.DepthMask;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Anti-xray on Fabric: the worlds, the block changes and the sending of real blocks and chunks. The packet
 * rewriting is the shared {@link AntiXrayCore}, as on Bukkit.
 *
 * Block changes come from one hook ({@code ServerLevel.sendBlockUpdated}, every change the clients are told
 * about): a covering block that stops covering (broken, exploded, burnt, fallen, pushed) reveals its
 * neighbours, a covering block that appears on a chunk border updates the border. The changes of a tick are
 * revealed together on the next one. World names are the dimension paths (overworld, the_nether, the_end).
 */
final class FabricAntiXray extends AntiXrayCore<ServerLevel> {

    /** beyond this many blocks in 2 ticks it is not a fall, it is a teleport */
    private static final double MAX_DROP = 20.0;

    private final PrismaFabric mod;
    private final Map<ServerLevel, List<int[]>> uncovered = new HashMap<>();
    private final Map<UUID, Double> lastY = new HashMap<>();

    FabricAntiXray(PrismaFabric mod) {
        this.mod = mod;
    }

    static String worldName(net.minecraft.world.level.Level level) {
        return level.dimension().identifier().getPath();
    }

    /** 0 overworld-like, 1 nether-like, 2 end-like (Bukkit's Environment). */
    private static int env(ServerLevel level) {
        if (level.dimensionType().hasCeiling()) {
            return 1;
        }
        return level.dimensionType().hasEnderDragonFight() ? 2 : 0;
    }

    @Override
    protected boolean occluding(String name) {
        Identifier id = Identifier.tryParse(name.toLowerCase(Locale.ROOT));
        if (id == null) {
            return BlockTable.Heuristics.occluding(name);
        }
        return BuiltInRegistries.BLOCK.getOptional(id).map(b -> b.defaultBlockState().canOcclude())
                .orElseGet(() -> BlockTable.Heuristics.occluding(name));
    }

    // =====================================================================
    //  the platform's side
    // =====================================================================

    @Override
    protected String worldName(ServerLevel world) {
        return worldName((net.minecraft.world.level.Level) world);
    }

    @Override
    protected boolean chunkLoaded(ServerLevel world, int cx, int cz) {
        return world.hasChunk(cx, cz);
    }

    @Override
    protected String blockName(ServerLevel world, int x, int y, int z) {
        return FabricBlockWorld.blockName(world.getBlockState(new BlockPos(x, y, z)));
    }

    @Override
    protected List<Object[]> playersIn(ServerLevel world) {
        List<Object[]> out = new ArrayList<>();
        for (ServerPlayer player : world.players()) {
            out.add(new Object[]{player.getUUID(), player.getBlockX(), player.getBlockZ()});
        }
        return out;
    }

    @Override
    protected int viewDistance() {
        MinecraftServer server = mod.server();
        return server == null ? 10 : server.getPlayerList().getViewDistance();
    }

    @Override
    protected void sendReal(ServerLevel world, UUID uuid, List<int[]> blocks) {
        ServerPlayer player = mod.player(uuid);
        if (player == null || player.connection == null) {
            return;
        }
        for (int[] b : blocks) {
            BlockPos pos = new BlockPos(b[0], b[1], b[2]);
            player.connection.send(new ClientboundBlockUpdatePacket(world, pos));
            if (b[3] != 0) {
                BlockEntity tile = world.getBlockEntity(pos);
                Packet<?> data = tile == null ? null : tile.getUpdatePacket();
                if (data != null) {
                    player.connection.send(data);
                }
            }
        }
    }

    @Override
    protected void resendChunk(ServerLevel world, int cx, int cz) {
        LevelChunk chunk = world.getChunkSource().getChunkNow(cx, cz);
        if (chunk == null) {
            return;
        }
        List<ServerPlayer> viewers = world.getChunkSource().chunkMap.getPlayers(new ChunkPos(cx, cz), false);
        if (viewers.isEmpty()) {
            return;
        }
        ClientboundLevelChunkWithLightPacket packet =
                new ClientboundLevelChunkWithLightPacket(chunk, world.getLightEngine(), null, null);
        for (ServerPlayer viewer : viewers) {
            viewer.connection.send(packet);
        }
    }

    @Override
    protected ServerLevel worldOf(UUID uuid) {
        ServerPlayer player = mod.player(uuid);
        return player == null ? null : player.level();
    }

    @Override
    protected int[] blockOf(UUID uuid) {
        ServerPlayer player = mod.player(uuid);
        return player == null ? null : new int[]{player.getBlockX(), player.getBlockZ()};
    }

    @Override
    protected boolean mainThread() {
        MinecraftServer server = mod.server();
        return server != null && server.isSameThread();
    }

    // =====================================================================
    //  players and blocks (main thread)
    // =====================================================================

    void track(ServerPlayer player) {
        ServerLevel level = player.level();
        track(player.getUUID(), worldName(level), env(level));
        lastY.put(player.getUUID(), player.getY());
        // the world's chunks are sent from scratch anyway (join, respawn, world change)
        applyFloorSilently(player.getUUID(), floor(player, 0.0));
    }

    void forget(UUID uuid) {
        quit(uuid);
        lastY.remove(uuid);
    }

    /** From the block update hook: a block changed from {@code before} to {@code after}. */
    void blockUpdated(ServerLevel level, BlockPos pos, BlockState before, BlockState after) {
        if (!isActive() || before == after) {
            return;
        }
        boolean coveredBefore = covers(before);
        boolean coversNow = covers(after);
        if (coversNow && !coveredBefore) {
            placed(worldName(level), pos.getX(), pos.getY(), pos.getZ(), FabricBlockWorld.blockName(after));
        } else if (coveredBefore && !coversNow) {
            uncovered.computeIfAbsent(level, l -> new ArrayList<>()).add(new int[]{pos.getX(), pos.getY(), pos.getZ()});
        }
    }

    private boolean covers(BlockState state) {
        return !state.isAir() && covers(FabricBlockWorld.blockName(state));
    }

    /**
     * Every tick: the uncovered blocks of the last tick are revealed; every 2 ticks the players' floors follow
     * them (someone falling fast gets the drop of about 12 ticks as margin).
     */
    void tick(MinecraftServer server, long tick) {
        if (!uncovered.isEmpty()) {
            for (Map.Entry<ServerLevel, List<int[]>> e : uncovered.entrySet()) {
                changed(e.getKey(), e.getValue());
            }
            uncovered.clear();
        }
        if (tick % 2 != 0 || !isActive()) {
            return;
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            double y = player.getY();
            Double before = lastY.put(player.getUUID(), y);
            double drop = before == null ? 0.0 : before - y;
            if (drop < 0.0 || drop > MAX_DROP) {
                drop = 0.0;
            }
            applyFloor(player.getUUID(), player.level(), floor(player, drop * 6.0), player.getBlockX(),
                    player.getBlockZ());
        }
    }

    /**
     * Teleport in the same world: the destination floor applies immediately, so the new chunks are sent
     * correctly; if it got lower, the chunks already sent around the arrival point are resent.
     */
    void teleported(ServerPlayer player) {
        if (!isActive()) {
            return;
        }
        lastY.put(player.getUUID(), player.getY());
        int previous = applyFloorSilently(player.getUUID(), floor(player, 0.0));
        int now = getFloor(player.getUUID());
        if (previous == DepthMask.NONE || (now != DepthMask.NONE && now >= previous)) {
            return;
        }
        refreshNear(player.getUUID(), player.level(), player.getBlockX(), player.getBlockZ());
    }

    private int floor(ServerPlayer player, double extra) {
        ServerLevel level = player.level();
        boolean seesAll = player.isSpectator() || Perms.has(player, "prisma.xray.bypass");
        return computeFloor(worldName(level), env(level) == 0, level.getMinY(), player.getY(), seesAll, extra);
    }
}
