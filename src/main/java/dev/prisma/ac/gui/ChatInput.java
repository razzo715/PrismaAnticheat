package dev.prisma.ac.gui;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.staff.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerChatEvent;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * "Type the value in chat": the menu closes, the player's next message
 * does not go to chat but to the GUI, then the menu reopens.
 * "annulla" (cancel) (or 2 minutes of silence) leaves everything as it was.
 */
public final class ChatInput implements Listener {

    private static final long TIMEOUT_MS = 120_000L;

    private record Pending(Consumer<String> onInput, Runnable onCancel, long expires) {
    }

    private final PrismaPlugin plugin;
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();

    public ChatInput(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    /**
     * Asks for a text. {@code onInput} and {@code onCancel} run on the main thread.
     */
    public void ask(Player player, String prompt, Consumer<String> onInput, Runnable onCancel) {
        player.closeInventory();
        player.sendMessage(Text.color("&8&m------------------------------"));
        for (String line : prompt.split("\n")) {
            player.sendMessage(Text.color("&b" + line));
        }
        player.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&7Scrivi in chat, oppure &cannulla&7.", "&7Type in chat, or &ccancel&7.")));
        player.sendMessage(Text.color("&8&m------------------------------"));
        pending.put(player.getUniqueId(), new Pending(onInput, onCancel,
                System.currentTimeMillis() + TIMEOUT_MS));
    }

    public boolean isWaiting(Player player) {
        return pending.containsKey(player.getUniqueId());
    }

    /**
     * Forgets the pending question. Called when the staff member opens another
     * menu: the next chat line goes back to being chat, not a value.
     */
    public void cancel(Player player) {
        pending.remove(player.getUniqueId());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncPlayerChatEvent event) {
        Pending request = pending.remove(event.getPlayer().getUniqueId());
        if (request == null || System.currentTimeMillis() > request.expires()) {
            // No open question (or it expired): the message goes to chat
            // normally. Except a Discord webhook pasted late:
            // it is a password, it must not end up in the public chat.
            String lower = event.getMessage().toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("/api/webhooks/")) {
                event.setCancelled(true);
                event.getPlayer().sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cQuel link sembra un webhook di Discord: non l'ho mandato", "&cThat link looks like a Discord webhook: I did not send it")
                        + dev.prisma.ac.gui.Lang.t(" in chat. Riapri /prisma settings -> Discord e incollalo li'.", " to the chat. Reopen /prisma settings -> Discord and paste it there.")));
            }
            return;
        }
        event.setCancelled(true);
        String message = event.getMessage().trim();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (message.equalsIgnoreCase("annulla") || message.equalsIgnoreCase("cancel")) {
                event.getPlayer().sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&7Annullato.", "&7Cancelled.")));
                if (request.onCancel() != null) {
                    request.onCancel().run();
                }
                return;
            }
            // 0.12: the value typed in chat is a change made by this staff member
            dev.prisma.ac.staff.ConfigEditor editor = plugin.getStaff() == null ? null : plugin.getStaff().getEditor();
            if (editor != null) {
                editor.beginEdit(event.getPlayer());
            }
            try {
                request.onInput().accept(message);
            } finally {
                if (editor != null) {
                    editor.endEdit();
                }
            }
        });
    }

}
