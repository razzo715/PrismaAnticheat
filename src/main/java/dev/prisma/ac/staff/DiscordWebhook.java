package dev.prisma.ac.staff;

import dev.prisma.ac.PrismaPlugin;
import org.bukkit.ChatColor;
import org.bukkit.configuration.file.FileConfiguration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Messages to a private Discord channel via a webhook: alerts, punishments and
 * (if you want) the staff chat.
 *
 * Never on the main thread: messages are queued and a separate thread
 * sends them one every 2 seconds (Discord accepts about 30 messages per minute
 * per webhook; if the queue fills up the oldest ones are lost, the server is not).
 * Alerts for the same player on the same check are sent at most
 * once every {@code alertCooldownSeconds}.
 */
public final class DiscordWebhook {

    private final PrismaPlugin plugin;
    private final BlockingQueue<String> queue = new ArrayBlockingQueue<>(30);
    private final Map<String, Long> lastAlert = new ConcurrentHashMap<>();
    private volatile HttpClient client;
    private volatile Thread worker;
    private volatile boolean running;

    private volatile boolean enabled;
    private volatile String url = "";
    private volatile String username = "PrismaAC";
    private volatile boolean alerts = true;
    private volatile boolean punishments = true;
    private volatile boolean staffChat;
    private volatile long alertCooldownMs = 30_000L;
    private volatile boolean errorLogged;

    public DiscordWebhook(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    public void load(FileConfiguration config) {
        url = config.getString("discord.webhook", "").trim();
        enabled = config.getBoolean("discord.enabled", false) && url.startsWith("https://");
        username = config.getString("discord.name", "PrismaAC");
        alerts = config.getBoolean("discord.alerts", true);
        punishments = config.getBoolean("discord.punishments", true);
        staffChat = config.getBoolean("discord.staffChat", false);
        alertCooldownMs = (long) (Math.max(0.0, config.getDouble("discord.alertCooldownSeconds", 30.0)) * 1000.0);
        errorLogged = false;
        if (enabled) {
            start();
        }
    }

    private synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        worker = new Thread(this::loop, "PrismaAC-Discord");
        worker.setDaemon(true);
        worker.start();
    }

    public synchronized void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt();
        }
        queue.clear();
    }

    private void loop() {
        while (running) {
            try {
                String content = queue.take();
                post(content);
                Thread.sleep(2000L);
            } catch (InterruptedException stop) {
                return;
            } catch (RuntimeException error) {
                // never let the thread die because of a message
            }
        }
    }

    private void post(String content) {
        if (!enabled) {
            return;
        }
        String json = "{\"username\":\"" + escape(username) + "\",\"content\":\"" + escape(content)
                + "\",\"allowed_mentions\":{\"parse\":[]}}";
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() >= 300 && !errorLogged) {
                errorLogged = true;
                plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Discord ha risposto ", "Discord answered ") + response.statusCode()
                        + dev.prisma.ac.gui.Lang.t(": controlla l'URL del webhook (il messaggio non si ripete).", ": check the webhook URL (this message is not repeated)."));
            }
        } catch (Exception error) {
            if (!errorLogged) {
                errorLogged = true;
                plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Discord non raggiungibile: ", "Discord unreachable: ") + error.getMessage()
                        + dev.prisma.ac.gui.Lang.t(" (il messaggio non si ripete).", " (this message is not repeated)."));
            }
        }
    }

    /** Adds to the queue; if it is full, drops the oldest. */
    private void enqueue(String content) {
        if (!enabled || content == null || content.isBlank()) {
            return;
        }
        String clean = ChatColor.stripColor(Text.color(content));
        if (clean.length() > 1900) {
            clean = clean.substring(0, 1900) + "...";
        }
        while (!queue.offer(clean)) {
            queue.poll();
        }
    }

    public void alert(String player, String check, String info, double vl, int ping) {
        if (!enabled || !alerts) {
            return;
        }
        String key = player + "|" + check;
        long now = System.currentTimeMillis();
        Long last = lastAlert.get(key);
        if (last != null && now - last < alertCooldownMs) {
            return;
        }
        lastAlert.put(key, now);
        if (lastAlert.size() > 5000) {
            lastAlert.clear();
        }
        enqueue(":warning: **" + player + dev.prisma.ac.gui.Lang.t("** ha fallito **", "** failed **") + check + "** (" + info + ") - VL "
                + Math.round(vl * 10.0) / 10.0 + " - ping " + ping + " ms");
    }

    public void punishment(String player, String staff, String type, String reason, String duration) {
        if (enabled && punishments) {
            enqueue(":hammer: **" + player + "** - " + type + " (" + duration + dev.prisma.ac.gui.Lang.t(") da **", ") by **") + staff + "**: " + reason);
        }
    }

    public void unban(String player, String staff) {
        if (enabled && punishments) {
            enqueue(":white_check_mark: **" + player + dev.prisma.ac.gui.Lang.t("** sbannato da **", "** unbanned by **") + staff + "**");
        }
    }

    /** Banwave (queue and wave): like punishments. */
    public void banwave(String message) {
        if (enabled && punishments) {
            enqueue(message);
        }
    }

    public void staffChat(String from, String message) {
        if (enabled && staffChat) {
            enqueue(":speech_balloon: [Staff] **" + from + "**: " + message);
        }
    }

    public void info(String message) {
        enqueue(message);
    }

    public boolean isEnabled() {
        return enabled;
    }

    private static String escape(String text) {
        StringBuilder out = new StringBuilder(text.length() + 16);
        for (char c : text.toCharArray()) {
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        return out.toString();
    }
}
