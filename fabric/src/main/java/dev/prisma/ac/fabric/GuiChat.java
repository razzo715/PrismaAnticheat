package dev.prisma.ac.fabric;

import dev.prisma.ac.gui.Lang;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.minecraft.server.level.ServerPlayer;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * "Type the value in chat", as the plugin's ChatInput: the menu closes, the player's next message does not go to
 * chat but to the menu, then the menu reopens. "annulla"/"cancel" (or 2 minutes of silence) leaves everything as it
 * was.
 */
final class GuiChat {

    private static final long TIMEOUT_MS = 120_000L;

    private record Pending(Consumer<String> onInput, Runnable onCancel, long expires) {
    }

    private final PrismaFabric mod;
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();

    GuiChat(PrismaFabric mod) {
        this.mod = mod;
    }

    void register() {
        ServerMessageEvents.ALLOW_CHAT_MESSAGE.register((message, sender, params) ->
                !intercept(sender, message.signedContent()));
    }

    /** Asks for a text; {@code onInput} and {@code onCancel} run on the main thread. */
    void ask(ServerPlayer player, String prompt, Consumer<String> onInput, Runnable onCancel) {
        player.closeContainer();
        send(player, "&8&m------------------------------");
        for (String line : prompt.split("\n")) {
            send(player, "&b" + line);
        }
        send(player, Lang.t("&7Scrivi in chat, oppure &cannulla&7.", "&7Type in chat, or &ccancel&7."));
        send(player, "&8&m------------------------------");
        pending.put(player.getUUID(), new Pending(onInput, onCancel, System.currentTimeMillis() + TIMEOUT_MS));
    }

    /** Forgets the pending question (another menu was opened: the next line is chat again). */
    void cancel(ServerPlayer player) {
        pending.remove(player.getUUID());
    }

    void forget(UUID uuid) {
        pending.remove(uuid);
    }

    /** @return true if the message was an answer and must not reach the chat */
    private boolean intercept(ServerPlayer player, String raw) {
        Pending request = pending.remove(player.getUUID());
        if (request == null || System.currentTimeMillis() > request.expires()) {
            return false;
        }
        String message = raw.trim();
        mod.platform().runSync(() -> {
            if (message.equalsIgnoreCase("annulla") || message.equalsIgnoreCase("cancel")) {
                send(player, Lang.t("&7Annullato.", "&7Cancelled."));
                if (request.onCancel() != null) {
                    request.onCancel().run();
                }
                return;
            }
            mod.gui().actor(player); // a value typed for the settings menu is this player's change (staff log)
            try {
                request.onInput().accept(message);
            } finally {
                mod.gui().actor(null);
            }
        });
        return true;
    }

    private static void send(ServerPlayer player, String text) {
        player.sendSystemMessage(FabricPlatform.text(text));
    }
}
