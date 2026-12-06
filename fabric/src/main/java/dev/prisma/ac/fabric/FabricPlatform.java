package dev.prisma.ac.fabric;

import dev.prisma.ac.Settings;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.platform.BlockWorld;
import dev.prisma.ac.platform.ConfigView;
import dev.prisma.ac.platform.Platform;
import dev.prisma.ac.platform.PlayerHandle;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.io.File;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/** The Fabric platform: the server's services behind the platform-independent core. */
public final class FabricPlatform extends Platform {

    private final PrismaFabric mod;
    private final Logger logger;
    private final Queue<Runnable> nextTick = new ConcurrentLinkedQueue<>();
    private final ExecutorService async = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "PrismaAC-async");
        t.setDaemon(true);
        return t;
    });

    FabricPlatform(PrismaFabric mod, Logger logger) {
        this.mod = mod;
        this.logger = logger;
    }

    /** Server tick start: the tasks scheduled with runSync (as the Bukkit scheduler does). */
    void drain() {
        Runnable task;
        int budget = 10_000;
        while (budget-- > 0 && (task = nextTick.poll()) != null) {
            try {
                task.run();
            } catch (RuntimeException error) {
                logger.log(java.util.logging.Level.WARNING, "PrismaAC task failed", error);
            }
        }
    }

    void shutdown() {
        nextTick.clear();
        async.shutdownNow();
    }

    /** {@code &} color codes to section signs, like Bukkit's ChatColor.translateAlternateColorCodes. */
    public static String colors(String text) {
        char[] c = text.toCharArray();
        for (int i = 0; i < c.length - 1; i++) {
            if (c[i] == '&' && "0123456789AaBbCcDdEeFfKkLlMmNnOoRrXx".indexOf(c[i + 1]) >= 0) {
                c[i] = '\u00A7';
                c[i + 1] = Character.toLowerCase(c[i + 1]);
            }
        }
        return new String(c);
    }

    public static Component text(String withAmpersands) {
        return Component.literal(colors(withAmpersands));
    }

    @Override
    public Logger logger() {
        return logger;
    }

    @Override
    public File dataFolder() {
        return mod.dataFolder();
    }

    @Override
    public boolean isRunning() {
        return mod.server() != null;
    }

    @Override
    public Settings settings() {
        return mod.settings();
    }

    @Override
    public ConfigView config() {
        return mod.config();
    }

    @Override
    public String name() {
        return "fabric";
    }

    @Override
    public void runSync(Runnable task) {
        if (mod.server() != null) {
            nextTick.add(task);
        }
    }

    @Override
    public void runAsync(Runnable task) {
        if (!async.isShutdown()) {
            async.execute(task);
        }
    }

    @Override
    public PlayerHandle player(UUID uuid) {
        ServerPlayer player = mod.player(uuid);
        return player == null ? null : new FabricPlayerHandle(player);
    }

    @Override
    public BlockWorld world(UUID uuid) {
        ServerPlayer player = mod.player(uuid);
        return player == null ? null : new FabricBlockWorld(player.level());
    }

    @Override
    public boolean allowFlag(PlayerData data, Check check, String info, boolean punishable) {
        return !mod.isVanished(data.getUuid());
    }

    @Override
    public void handleViolation(PlayerData data, Check check, String info) {
        MinecraftServer server = mod.server();
        if (server == null) {
            return;
        }
        Settings settings = mod.settings();
        String message = settings.getAlertFormat()
                .replace("%player%", data.getName())
                .replace("%check%", check.getCategory() + " " + check.getName())
                .replace("%info%", info)
                .replace("%vl%", String.valueOf(MathUtil.round(data.getTotalVl(), 1)));
        runSync(() -> {
            ServerPlayer suspect = mod.player(data.getUuid());
            if (suspect != null && Perms.has(suspect, "prisma.bypass")) {
                return;
            }
            // alerts turned off for this check (alerts: 0, as on Bukkit): only the log line remains. A section missing
            // from an older server file (Fabric does not migrate it) takes the jar's value, so a new check stays at 0.
            String name = check.getName();
            double factoryAlerts = mod.factory().getDouble("checks." + name + ".alerts", 1.0);
            if (settings.getCheckValue(name, "alerts", factoryAlerts) >= 0.5) {
                mod.alerts().broadcast(server, message);
            }
            mod.flagLog(data, check, info);
            mod.punishments().evaluate(data, check);
        });
    }

    @Override
    public void sendDebug(PlayerData data, String message) {
        MinecraftServer server = mod.server();
        if (server == null) {
            return;
        }
        Component line = text("&8[&bD&8] &f" + data.getName() + " &8| " + message);
        runSync(() -> {
            for (UUID uuid : data.getDebugViewers()) {
                ServerPlayer viewer = server.getPlayerList().getPlayer(uuid);
                if (viewer != null) {
                    viewer.sendSystemMessage(line);
                }
            }
        });
    }

    @Override
    public dev.prisma.ac.record.RecorderService recorder() {
        return mod.recorder();
    }

    @Override
    public dev.prisma.ac.ml.AimModel aimModel() {
        return mod.aimModel();
    }

    @Override
    public double tickRate() {
        MinecraftServer server = mod.server();
        if (server == null) {
            return 20.0;
        }
        net.minecraft.server.ServerTickRateManager ticks = server.tickRateManager();
        return ticks.isFrozen() || ticks.isSteppingForward() || ticks.isSprinting() ? -1.0 : ticks.tickrate();
    }
}
