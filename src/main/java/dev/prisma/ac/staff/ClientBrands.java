package dev.prisma.ac.staff;

import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.configuration.client.WrapperConfigClientPluginMessage;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPluginMessage;
import dev.prisma.ac.PrismaPlugin;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The client "brand": the name the client declares for itself (vanilla,
 * fabric, forge, lunarclient, feather...). It arrives on the
 * {@code minecraft:brand} channel, in the configuration phase (1.20.2+) or in game
 * (old clients).
 *
 * It is only what the client DECLARES: a rigged client can write
 * "vanilla". It serves the staff as a hint (%client-brand% in alerts,
 * notice on join), never as proof.
 */
public final class ClientBrands extends PacketListenerAbstract implements Listener {

    private final PrismaPlugin plugin;
    private final Map<UUID, String> brands = new ConcurrentHashMap<>();
    private volatile boolean joinAlerts = true;
    private volatile boolean onlyModded;

    public ClientBrands(PrismaPlugin plugin) {
        super(PacketListenerPriority.MONITOR);
        this.plugin = plugin;
    }

    public void load(FileConfiguration config) {
        joinAlerts = config.getBoolean("client-brand.alertOnJoin", true);
        onlyModded = config.getBoolean("client-brand.onlyModded", false);
    }

    /** The declared brand, or "?" if it has not arrived (yet). */
    public String brand(UUID uuid) {
        String brand = brands.get(uuid);
        return brand == null ? "?" : brand;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        try {
            String channel;
            byte[] data;
            if (event.getPacketType() == PacketType.Configuration.Client.PLUGIN_MESSAGE) {
                WrapperConfigClientPluginMessage w = new WrapperConfigClientPluginMessage(event);
                channel = w.getChannelName();
                data = w.getData();
            } else if (event.getPacketType() == PacketType.Play.Client.PLUGIN_MESSAGE) {
                WrapperPlayClientPluginMessage w = new WrapperPlayClientPluginMessage(event);
                channel = w.getChannelName();
                data = w.getData();
            } else {
                return;
            }
            if (channel == null || !(channel.equals("minecraft:brand") || channel.equals("MC|Brand"))) {
                return;
            }
            UUID uuid = event.getUser() == null ? null : event.getUser().getUUID();
            if (uuid == null || data == null) {
                return;
            }
            String brand = clean(readString(data));
            if (!brand.isEmpty()) {
                brands.put(uuid, brand);
            }
        } catch (RuntimeException ignored) {
            // a weird packet must not break anything
        }
    }

    /**
     * The brand is chosen by the client: no colors (&amp;, §), no control
     * characters or line breaks, at most 32 characters. This way it cannot end up
     * in staff messages as fake or colored text.
     */
    static String clean(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(raw.length(), 32));
        for (int i = 0; i < raw.length() && out.length() < 32; i++) {
            char c = raw.charAt(i);
            if (c == '\u00a7' || c == '&' || Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                    || Character.isSurrogate(c)) {
                continue;
            }
            out.append(c);
        }
        return out.toString().trim();
    }

    /** Minecraft string: VarInt length + UTF-8. */
    static String readString(byte[] data) {
        int value = 0;
        int position = 0;
        int i = 0;
        while (i < data.length) {
            byte b = data[i++];
            value |= (b & 0x7F) << position;
            if ((b & 0x80) == 0) {
                break;
            }
            position += 7;
            if (position >= 32) {
                return null;
            }
        }
        if (value < 0 || i + value > data.length) {
            // some clients send the string without a length
            return new String(data, StandardCharsets.UTF_8).trim();
        }
        return new String(data, i, value, StandardCharsets.UTF_8);
    }

    static boolean isVanilla(String brand) {
        String b = brand.toLowerCase(Locale.ROOT);
        return b.equals("vanilla") || b.equals("paper") || b.equals("spigot");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        if (!joinAlerts) {
            return;
        }
        Player player = event.getPlayer();
        // On old clients the brand arrives after joining: wait a moment.
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline()) {
                return;
            }
            String brand = brand(player.getUniqueId());
            if (onlyModded && (brand.equals("?") || isVanilla(brand))) {
                return;
            }
            String line = Text.color(Text.PREFIX + "&f" + player.getName() + dev.prisma.ac.gui.Lang.t(" &7entra con &b", " &7joined with &b") + brand);
            for (UUID uuid : plugin.getAlertViewers()) {
                Player viewer = Bukkit.getPlayer(uuid);
                if (viewer != null && !viewer.equals(player)) {
                    viewer.sendMessage(line);
                }
            }
        }, 40L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        brands.remove(event.getPlayer().getUniqueId());
    }
}
