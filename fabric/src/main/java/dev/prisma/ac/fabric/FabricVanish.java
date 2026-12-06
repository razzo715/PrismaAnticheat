package dev.prisma.ac.fabric;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.log.StaffAudit;
import dev.prisma.ac.platform.ConfigView;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.yaml.snakeyaml.Yaml;

import java.io.File;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Staff vanish on Fabric, as the plugin's VanishService: the staffer disappears for anyone without
 * {@code prisma.vanish.see}, at three levels.
 * <ol>
 *   <li>The entity: the server's tracker never sends them ({@link FabricTracker#allow}, before the anti-ESP).</li>
 *   <li>The tab list: PLAYER_INFO_REMOVE is sent right away to everyone who must not see them.</li>
 *   <li>The outgoing filter (PacketEvents, {@code vanish.packetFilter}): every PLAYER_INFO_UPDATE is stripped of
 *       their entry for anyone who cannot see them, whatever mod tries to put them back in the tab list.</li>
 * </ol>
 * Join, quit and death messages of a vanished player are not broadcast; with {@code vanish.fakeMessages} the others
 * see a fake "left" / "joined" when the staffer vanishes / comes back. {@code vanish.invulnerable}: no damage (in
 * FabricEvents). {@code vanish.persist}: who is vanished survives restarts ({@code vanish.yml}, the plugin's
 * format). Not on Fabric yet: no item pickup, no mob targeting, no pressure plates, the server list sample.
 *
 * The sets are concurrent: the packet filter runs on the network threads. Everything else is main thread.
 */
final class FabricVanish {

    static final String SEE_PERMISSION = "prisma.vanish.see";

    private final PrismaFabric mod;
    private final Set<UUID> vanished = ConcurrentHashMap.newKeySet();
    /** online players who can see vanished ones (refreshed every second, read by the packet filter) */
    private final Set<UUID> seers = ConcurrentHashMap.newKeySet();
    /** joined during this tick: their "joined" goes out before they are in the player list */
    private final Map<UUID, ServerPlayer> inTransit = new ConcurrentHashMap<>();
    private final Set<UUID> joining = ConcurrentHashMap.newKeySet();
    /** quit without persist: out of the vanished set once out of the player list ("left" may come after the quit) */
    private final Set<UUID> leaving = ConcurrentHashMap.newKeySet();
    private volatile boolean fakeMessages = true;
    private volatile boolean persist = true;
    private volatile boolean invulnerable = true;
    private volatile boolean actionBar = true;
    private volatile boolean packetFilter = true;
    private boolean started;

    FabricVanish(PrismaFabric mod) {
        this.mod = mod;
    }

    void load(ConfigView config) {
        fakeMessages = config.getBoolean("vanish.fakeMessages", true);
        persist = config.getBoolean("vanish.persist", true);
        invulnerable = config.getBoolean("vanish.invulnerable", true);
        actionBar = config.getBoolean("vanish.actionBar", true);
        packetFilter = config.getBoolean("vanish.packetFilter", true);
    }

    /** Server start: who was vanished comes back vanished; the tab list filter is installed. */
    void start() {
        if (started) {
            return;
        }
        started = true;
        File file = file();
        if (persist && file != null && file.isFile()) {
            try (Reader in = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
                Object root = new Yaml().load(in);
                if (root instanceof Map<?, ?> map && map.get("vanished") instanceof List<?> list) {
                    for (Object raw : list) {
                        try {
                            vanished.add(UUID.fromString(String.valueOf(raw)));
                        } catch (IllegalArgumentException ignored) {
                            // a line broken by hand: skipped
                        }
                    }
                }
            } catch (Exception broken) {
                mod.logger().warning("vanish.yml unreadable: " + broken);
            }
        }
        try {
            PacketEvents.getAPI().getEventManager().registerListener(new TabFilter());
        } catch (Throwable missing) {
            // without PacketEvents the checks are off anyway (PrismaFabric logs it)
        }
    }

    /** Server stop: saved; nobody stays hidden if the mod is removed. */
    void stop() {
        save();
    }

    boolean isVanished(UUID uuid) {
        return uuid != null && vanished.contains(uuid);
    }

    boolean canSee(ServerPlayer viewer) {
        return Perms.has(viewer, SEE_PERMISSION);
    }

    /**
     * {@code target} is vanished and {@code viewer} cannot see them. Called by the tracker very often: it reads the
     * seers set (refreshed on join and every second), not the permissions.
     */
    boolean hiddenFrom(ServerPlayer viewer, ServerPlayer target) {
        return viewer != target && !vanished.isEmpty() && vanished.contains(target.getUUID())
                && !seers.contains(viewer.getUUID());
    }

    /** As {@link #hiddenFrom(ServerPlayer, ServerPlayer)}, by UUID: the locator bar's filter on the way out (any thread). */
    boolean hiddenFrom(UUID viewer, UUID target) {
        return !vanished.isEmpty() && !viewer.equals(target) && vanished.contains(target) && !seers.contains(viewer);
    }

    boolean isInvulnerable(ServerPlayer player) {
        return invulnerable && isVanished(player.getUUID());
    }

    // =====================================================================
    //  command
    // =====================================================================

    void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        List<String> labels = new ArrayList<>(List.of("pvanish", "sparisci"));
        if (dispatcher.getRoot().getChild("vanish") == null) {
            labels.add("vanish");
        }
        for (String label : labels) {
            dispatcher.register(Commands.literal(label)
                    .requires(source -> Perms.has(source, "prisma.vanish"))
                    .executes(this::self)
                    .then(Commands.argument("player", StringArgumentType.word())
                            .suggests((c, b) -> {
                                String typed = b.getRemaining().toLowerCase(Locale.ROOT);
                                if ("list".startsWith(typed)) {
                                    b.suggest("list");
                                }
                                for (ServerPlayer p : c.getSource().getServer().getPlayerList().getPlayers()) {
                                    if (p.getGameProfile().name().toLowerCase(Locale.ROOT).startsWith(typed)) {
                                        b.suggest(p.getGameProfile().name());
                                    }
                                }
                                return b.buildFuture();
                            })
                            .executes(this::other)));
        }
    }

    private int self(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null) {
            send(ctx.getSource(), Lang.t("&cDalla console: /pvanish <giocatore> oppure list.",
                    "&cFrom the console: /pvanish <player> or list."));
            return 0;
        }
        toggle(player, player.getGameProfile().name(), player.getUUID());
        return 1;
    }

    private int other(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        String arg = StringArgumentType.getString(ctx, "player");
        if (arg.equalsIgnoreCase("list") || arg.equalsIgnoreCase("lista")) {
            List<String> names = onlineVanishedNames(source.getServer());
            send(source, Lang.t("&bIn vanish: &f", "&bIn vanish: &f")
                    + (names.isEmpty() ? Lang.t("nessuno", "nobody") : String.join(", ", names)));
            return 1;
        }
        if (!Perms.has(source, "prisma.vanish.others")) {
            send(source, Lang.t("&cServe prisma.vanish.others per gli altri giocatori.",
                    "&cprisma.vanish.others is needed for other players."));
            return 0;
        }
        ServerPlayer target = source.getServer().getPlayerList().getPlayerByName(arg);
        if (target == null) {
            send(source, "&c" + arg + Lang.t(" non e' online.", " is not online."));
            return 0;
        }
        ServerPlayer staff = source.getPlayer();
        boolean now = toggle(target, staff == null ? "Console" : staff.getGameProfile().name(),
                staff == null ? null : staff.getUUID());
        send(source, "&7" + target.getGameProfile().name() + (now ? Lang.t(" &bora e' in vanish", " &bis now in vanish")
                : Lang.t(" &cnon e' piu' in vanish", " &cis no longer in vanish")));
        return 1;
    }

    // =====================================================================
    //  hiding and showing (main thread)
    // =====================================================================

    /** @return true if now vanished */
    boolean toggle(ServerPlayer player, String staff, UUID staffId) {
        String name = player.getGameProfile().name();
        if (vanished.contains(player.getUUID())) {
            unvanish(player);
            StaffAudit.log(staff, staffId, StaffAudit.UNVANISH, name, "");
            return false;
        }
        vanish(player);
        StaffAudit.log(staff, staffId, StaffAudit.VANISH, name, "");
        return true;
    }

    private void vanish(ServerPlayer player) {
        if (!vanished.add(player.getUUID())) {
            return;
        }
        apply(player);
        save();
        if (fakeMessages) {
            fake(player, "multiplayer.player.left");
        }
        notifyStaff(player, "&7" + player.getGameProfile().name() + Lang.t(" &bora e' in vanish", " &bis now in vanish"));
    }

    private void unvanish(ServerPlayer player) {
        if (!vanished.remove(player.getUUID())) {
            return;
        }
        // first out of the set, THEN shown again: the tab entry must get past the filter
        MinecraftServer server = mod.server();
        if (server != null) {
            for (ServerPlayer viewer : server.getPlayerList().getPlayers()) {
                if (viewer == player || canSee(viewer)) {
                    continue;
                }
                viewer.connection.send(ClientboundPlayerInfoUpdatePacket.createPlayerInitializing(List.of(player)));
                FabricTracker.update(player, viewer);
            }
            // the server's locator bar connections are made again (a dot for whoever is not hidden by
            // the anti-ESP; the hidden ones get the direction on the anti-ESP's turn)
            FabricWaypoints.decideAll(player);
        }
        save();
        if (fakeMessages) {
            fake(player, "multiplayer.player.joined");
        }
        notifyStaff(player, "&7" + player.getGameProfile().name() + Lang.t(" &cnon e' piu' in vanish", " &cis no longer in vanish"));
        player.connection.send(new ClientboundSetActionBarTextPacket(Component.empty()));
    }

    /**
     * Actually hides: the entity (tracker), the tab entry and the locator bar's dot, for everyone who cannot see
     * vanished players. The player is already in the vanished set, so the server's waypoint decision leaves them out.
     */
    private void apply(ServerPlayer player) {
        MinecraftServer server = mod.server();
        if (server == null) {
            return;
        }
        ClientboundPlayerInfoRemovePacket removal = new ClientboundPlayerInfoRemovePacket(List.of(player.getUUID()));
        for (ServerPlayer viewer : server.getPlayerList().getPlayers()) {
            if (viewer == player || canSee(viewer)) {
                continue;
            }
            FabricTracker.update(player, viewer); // the tracker now removes the entity from that client
            viewer.connection.send(removal);
            mod.visibility().vanished(viewer, player); // the anti-ESP's direction, if it had one, leaves too
        }
        // the server's connections of the vanished player are closed now (their removal goes out)
        FabricWaypoints.decideAll(player);
    }

    /** The vanilla join/quit message, translated by each client, to whoever cannot see vanished players. */
    private void fake(ServerPlayer player, String key) {
        MinecraftServer server = mod.server();
        if (server == null) {
            return;
        }
        Component message = Component.translatable(key, player.getDisplayName()).withStyle(ChatFormatting.YELLOW);
        for (ServerPlayer viewer : server.getPlayerList().getPlayers()) {
            if (viewer != player && !canSee(viewer)) {
                viewer.sendSystemMessage(message);
            }
        }
    }

    private void notifyStaff(ServerPlayer about, String text) {
        MinecraftServer server = mod.server();
        if (server == null) {
            return;
        }
        Component message = FabricPlatform.text("&8[&bVanish&8] " + text);
        for (ServerPlayer viewer : server.getPlayerList().getPlayers()) {
            if (viewer == about || canSee(viewer)) {
                viewer.sendSystemMessage(message);
            }
        }
    }

    // =====================================================================
    //  join, quit, every tick, broadcast messages
    // =====================================================================

    /**
     * Fabric's JOIN comes in the middle of {@code PlayerList.placeNewPlayer}: before the "joined" message, before the
     * player is in the player list and before the tab lists are sent. So here only the seers set and the players in
     * transit (for {@link #allowBroadcast}); the tab removals wait for {@link #tick}, after the vanilla entries.
     */
    void onJoin(ServerPlayer joined) {
        if (canSee(joined)) {
            seers.add(joined.getUUID());
        } else {
            seers.remove(joined.getUUID());
        }
        inTransit.put(joined.getUUID(), joined);
        joining.add(joined.getUUID());
        if (leaving.remove(joined.getUUID())) {
            // back before the last tick saw them gone: without persist the vanish ended with the quit
            vanished.remove(joined.getUUID());
        }
    }

    /**
     * Main thread (PrismaFabric moves Fabric's DISCONNECT there), before or after the "left" message: when
     * the client closes, DISCONNECT fires on Netty and the quit runs as a queued task, while "left" goes out at the
     * connection's next tick. Either order works: without {@code persist} the player leaves the vanished set in
     * {@link #settle}, once out of the player list, so their "left" is dropped.
     */
    void onQuit(ServerPlayer player) {
        seers.remove(player.getUUID());
        joining.remove(player.getUUID());
        if (!persist && vanished.contains(player.getUUID())) {
            leaving.add(player.getUUID());
        }
    }

    /** The tick after a join or a quit: the joiner is in the player list and has its tab list. */
    private void settle(MinecraftServer server) {
        for (UUID uuid : joining) {
            ServerPlayer joined = server.getPlayerList().getPlayer(uuid);
            if (joined == null) {
                continue;
            }
            if (!seers.contains(uuid)) {
                // the initial tab list may have them (packet filter off, or a mod sent it): out
                List<UUID> hidden = new ArrayList<>();
                for (UUID other : vanished) {
                    if (!other.equals(uuid) && server.getPlayerList().getPlayer(other) != null) {
                        hidden.add(other);
                    }
                }
                if (!hidden.isEmpty()) {
                    joined.connection.send(new ClientboundPlayerInfoRemovePacket(hidden));
                }
            }
            if (vanished.contains(uuid)) {
                apply(joined);
                notifyStaff(joined, "&7" + joined.getGameProfile().name() + Lang.t(" &bentrato in vanish", " &bjoined in vanish"));
            }
        }
        joining.clear(); // only the main thread adds (JOIN)
        inTransit.clear();
        leaving.removeIf(uuid -> {
            if (server.getPlayerList().getPlayer(uuid) != null) {
                return false; // still in the list: their "left" is not out yet, next tick
            }
            vanished.remove(uuid);
            return true;
        });
    }

    void tick(MinecraftServer server, long serverTick) {
        if (!inTransit.isEmpty() || !joining.isEmpty() || !leaving.isEmpty()) {
            settle(server);
        }
        if (serverTick % 20 == 0) {
            refreshSeers(server);
        }
        if (actionBar && serverTick % 40 == 0 && !vanished.isEmpty()) {
            Component bar = FabricPlatform.text(Lang.t("&b&lVANISH &7- nessuno ti vede &8(/pvanish per uscire)",
                    "&b&lVANISH &7- nobody can see you &8(/pvanish to leave)"));
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (vanished.contains(player.getUUID())) {
                    player.connection.send(new ClientboundSetActionBarTextPacket(bar));
                }
            }
        }
    }

    /** A staffer who gains or loses prisma.vanish.see sees the vanished players appear or disappear within a second. */
    private void refreshSeers(MinecraftServer server) {
        for (ServerPlayer viewer : server.getPlayerList().getPlayers()) {
            boolean now = canSee(viewer);
            boolean before = seers.contains(viewer.getUUID());
            if (now == before) {
                continue;
            }
            if (now) {
                seers.add(viewer.getUUID());
            } else {
                seers.remove(viewer.getUUID());
            }
            for (ServerPlayer target : server.getPlayerList().getPlayers()) {
                if (target == viewer || !vanished.contains(target.getUUID())) {
                    continue;
                }
                if (now) {
                    viewer.connection.send(ClientboundPlayerInfoUpdatePacket.createPlayerInitializing(List.of(target)));
                } else {
                    viewer.connection.send(new ClientboundPlayerInfoRemovePacket(List.of(target.getUUID())));
                    mod.visibility().vanished(viewer, target);
                }
                FabricTracker.update(target, viewer);
                FabricWaypoints.decide(viewer, target); // the dot appears or leaves with the entity
            }
        }
    }

    /**
     * From the broadcast hook: false for the join, quit and death messages of a vanished player (the staff gets
     * the vanish notices instead).
     */
    boolean allowBroadcast(Component message) {
        if (vanished.isEmpty() || !(message.getContents() instanceof TranslatableContents tc)) {
            return true;
        }
        String key = tc.getKey();
        if (!key.startsWith("multiplayer.player.joined") && !key.equals("multiplayer.player.left")
                && !key.startsWith("death.")) {
            return true;
        }
        Object[] args = tc.getArgs();
        if (args.length == 0) {
            return true;
        }
        String who = args[0] instanceof Component c ? c.getString() : String.valueOf(args[0]);
        MinecraftServer server = mod.server();
        if (server == null) {
            return true;
        }
        // the name in the message is the display name (team prefix and suffix included); whoever is joining is not
        // in the player list yet when their "joined" goes out
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (named(player, who)) {
                return false;
            }
        }
        for (ServerPlayer player : inTransit.values()) {
            if (named(player, who)) {
                return false;
            }
        }
        return true;
    }

    private boolean named(ServerPlayer player, String who) {
        return vanished.contains(player.getUUID()) && (who.equals(player.getGameProfile().name())
                || who.equals(player.getDisplayName().getString()));
    }

    List<String> onlineVanishedNames(MinecraftServer server) {
        List<String> names = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (vanished.contains(player.getUUID())) {
                names.add(player.getGameProfile().name());
            }
        }
        return names;
    }

    private File file() {
        File folder = mod.dataFolder();
        return folder == null ? null : new File(folder, "vanish.yml");
    }

    private void save() {
        File file = file();
        if (!persist || file == null) {
            return;
        }
        List<String> list = new ArrayList<>();
        for (UUID uuid : vanished) {
            list.add(uuid.toString());
        }
        try (Writer out = Files.newBufferedWriter(file.toPath(), StandardCharsets.UTF_8)) {
            new Yaml().dump(Map.of("vanished", list), out);
        } catch (Exception error) {
            mod.logger().warning(Lang.t("Non riesco a salvare vanish.yml: ", "Could not save vanish.yml: ") + error);
        }
    }

    private static void send(CommandSourceStack source, String text) {
        source.sendSystemMessage(FabricPlatform.text(text));
    }

    /** Strips vanished players from every tab list packet going to someone who cannot see them. Network thread. */
    private final class TabFilter extends PacketListenerAbstract {

        TabFilter() {
            super(PacketListenerPriority.HIGH);
        }

        @Override
        public void onPacketSend(PacketSendEvent event) {
            if (!packetFilter || vanished.isEmpty() || event.getPacketType() != PacketType.Play.Server.PLAYER_INFO_UPDATE
                    || event.getUser() == null) {
                return;
            }
            UUID viewer = event.getUser().getUUID();
            if (viewer == null || seers.contains(viewer)) {
                return;
            }
            WrapperPlayServerPlayerInfoUpdate packet = new WrapperPlayServerPlayerInfoUpdate(event);
            List<WrapperPlayServerPlayerInfoUpdate.PlayerInfo> entries = packet.getEntries();
            List<WrapperPlayServerPlayerInfoUpdate.PlayerInfo> kept = new ArrayList<>(entries.size());
            for (WrapperPlayServerPlayerInfoUpdate.PlayerInfo info : entries) {
                UUID id = info.getProfileId();
                if (id == null || id.equals(viewer) || !vanished.contains(id)) {
                    kept.add(info);
                }
            }
            if (kept.size() == entries.size()) {
                return;
            }
            if (kept.isEmpty()) {
                event.setCancelled(true);
            } else {
                packet.setEntries(kept);
                event.markForReEncode(true);
            }
        }
    }
}
