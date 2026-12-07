package dev.prisma.ac.fabric;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.log.DataFiles;
import dev.prisma.ac.log.PunishmentRecords;
import dev.prisma.ac.log.StaffAudit;
import dev.prisma.ac.log.ToolText;
import dev.prisma.ac.staff.PunishReason;
import dev.prisma.ac.util.ConsoleCommands;
import dev.prisma.ac.util.Durations;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.UserBanList;
import net.minecraft.server.players.UserBanListEntry;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * The staff's punishments on Fabric: {@code /pban} (also {@code /punish}, {@code /punisci}), {@code /punban}
 * ({@code /psbanna}) and {@code /pkick}, as the plugin's /pban, /punban, /pkick. Reasons, messages, options and the
 * history are the plugin's files ({@link PunishmentRecords}); bans go to the server's own ban list, so vanilla
 * refuses the login. Vanilla /ban, /kick and /pardon are left as they are.
 *
 * Differences from Bukkit: no chest menu (in game {@code /pban <player>} lists the reasons as chat buttons, and
 * choosing one is the confirmation), no replay saved as evidence and no Discord message (both Bukkit-only).
 * Main thread, except the lookup of an offline name, which may ask Mojang and runs on the async pool.
 */
final class FabricPunish {

    private static final List<String> DURATIONS = List.of("1h", "12h", "1d", "3d", "7d", "14d", "30d", "perm");

    private final PrismaFabric mod;
    private final PunishmentRecords records;
    /** name (lowercase) -> when it was last banned or kicked */
    private final Map<String, Long> lastPunished = new ConcurrentHashMap<>();
    /** true while an external command runs: if it calls PrismaAC back we do not loop */
    private boolean dispatching;

    FabricPunish(PrismaFabric mod) {
        this.mod = mod;
        this.records = new PunishmentRecords(mod.dataFolder(), mod.logger());
    }

    /** Reads punishments.yml and punishment-history.yml (startup and /prisma reload). */
    void load() {
        try (InputStream defaults = PrismaFabric.class.getClassLoader().getResourceAsStream(DataFiles.PUNISHMENTS)) {
            records.load(defaults);
        } catch (Exception broken) {
            records.load(null);
        }
    }

    PunishmentRecords records() {
        return records;
    }

    /** On join: the name belongs to this UUID (history entries given to the name move to it). */
    void onJoin(ServerPlayer player) {
        records.remember(player.getGameProfile().name(), player.getUUID());
    }

    /** Banned or kicked less than {@code millis} ms ago. */
    boolean punishedRecently(String name, long millis) {
        Long when = lastPunished.get(name.toLowerCase(Locale.ROOT));
        return when != null && System.currentTimeMillis() - when < millis;
    }

    // =====================================================================
    //  commands
    // =====================================================================

    void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        for (String label : List.of("pban", "punish", "punisci")) {
            dispatcher.register(ban(label));
        }
        for (String label : List.of("punban", "psbanna")) {
            dispatcher.register(Commands.literal(label)
                    .requires(source -> Perms.has(source, "prisma.unban"))
                    .executes(ctx -> usage(ctx, Lang.t("&cUso: /", "&cUsage: /") + label
                            + Lang.t(" <giocatore>", " <player>")))
                    .then(Commands.argument("player", StringArgumentType.word())
                            .suggests(this::bannedNames)
                            .executes(ctx -> {
                                String name = StringArgumentType.getString(ctx, "player");
                                result(ctx.getSource(), unban(name, staffName(ctx.getSource()), staffId(ctx.getSource())));
                                return 1;
                            })));
        }
        dispatcher.register(Commands.literal("pkick")
                .requires(source -> Perms.has(source, "prisma.kick"))
                .executes(ctx -> usage(ctx, Lang.t("&cUso: /pkick <giocatore> [motivo]", "&cUsage: /pkick <player> [reason]")))
                .then(Commands.argument("player", StringArgumentType.word())
                        .suggests(FabricPunish::onlineNames)
                        .executes(ctx -> kick(ctx, Lang.t("Comportamento sospetto", "Suspicious behavior")))
                        .then(Commands.argument("reason", StringArgumentType.greedyString())
                                .executes(ctx -> kick(ctx, StringArgumentType.getString(ctx, "reason"))))));
    }

    private LiteralArgumentBuilder<CommandSourceStack> ban(String label) {
        return Commands.literal(label)
                .requires(source -> Perms.has(source, "prisma.punish"))
                .executes(ctx -> {
                    send(ctx.getSource(), Lang.t("&cUso: &f/", "&cUsage: &f/") + label
                            + Lang.t(" <giocatore> &7(motivi)  &f/", " <player> &7(reasons)  &f/") + label
                            + Lang.t(" <giocatore> <durata> [motivo]", " <player> <duration> [reason]"));
                    send(ctx.getSource(), Lang.t("&7Durate: &f7 &8(giorni)&f, 7d, 12h, 30m, 2w, 1mo, perm  &7Motivi: &f",
                            "&7Durations: &f7 &8(days)&f, 7d, 12h, 30m, 2w, 1mo, perm  &7Reasons: &f") + reasonIds());
                    return 0;
                })
                .then(Commands.argument("player", StringArgumentType.word())
                        .suggests(FabricPunish::onlineNames)
                        .executes(ctx -> ban(ctx, label, ""))
                        .then(Commands.argument("rest", StringArgumentType.greedyString())
                                .suggests((c, b) -> {
                                    String typed = b.getRemaining().toLowerCase(Locale.ROOT);
                                    if (!typed.contains(" ")) {
                                        for (PunishReason r : records.reasons()) {
                                            if (r.getId().startsWith(typed)) {
                                                b.suggest(r.getId());
                                            }
                                        }
                                        if (Perms.has(c.getSource(), "prisma.ban")) {
                                            for (String d : DURATIONS) {
                                                if (d.startsWith(typed)) {
                                                    b.suggest(d);
                                                }
                                            }
                                        }
                                    }
                                    return b.buildFuture();
                                })
                                .executes(ctx -> ban(ctx, label, StringArgumentType.getString(ctx, "rest")))));
    }

    /** /pban: a duration first is an ad-hoc ban, then a preset reason, then free text (permanent, like vanilla /ban). */
    private int ban(CommandContext<CommandSourceStack> ctx, String label, String rest) {
        CommandSourceStack source = ctx.getSource();
        String target = StringArgumentType.getString(ctx, "player");
        String staff = staffName(source);
        UUID staffId = staffId(source);
        String[] words = rest.trim().isEmpty() ? new String[0] : rest.trim().split("\\s+");
        if (words.length == 0) {
            if (source.getPlayer() != null) {
                listReasons(source, label, target);
            } else {
                // like vanilla /ban from the console (other mods and scripts use it this way)
                ban(target, Lang.t("Bannato da un operatore", "Banned by an operator"), 0L, staff, staffId,
                        DataFiles.CUSTOM_REASON, error -> result(source, error));
            }
            return 1;
        }
        long duration = Durations.parse(words[0]);
        if (duration >= 0) {
            if (!Perms.has(source, "prisma.ban")) {
                send(source, Lang.t("&cPer un ban inventato serve prisma.ban: usa un motivo suggerito.",
                        "&cA custom ban needs prisma.ban: use a suggested reason."));
                return 0;
            }
            if (duration > 0 && duration < 60_000L) {
                send(source, Lang.t("&cDurata troppo corta: il minimo e' 1m.", "&cDuration too short: the minimum is 1m."));
                return 0;
            }
            String reason = words.length > 1 ? String.join(" ", java.util.Arrays.copyOfRange(words, 1, words.length))
                    : "Cheating";
            ban(target, reason, duration, staff, staffId, DataFiles.CUSTOM_REASON, error -> result(source, error));
            return 1;
        }
        PunishReason reason = records.reason(words[0]);
        if (reason != null) {
            apply(target, reason, staff, staffId, error -> result(source, error));
            return 1;
        }
        if (!Perms.has(source, "prisma.ban")) {
            send(source, Lang.t("&cNon capisco '", "&cI don't understand '") + words[0]
                    + Lang.t("'. &7Scrivi un motivo suggerito: &f", "'. &7Write a suggested reason: &f") + reasonIds());
            return 0;
        }
        ban(target, rest.trim(), 0L, staff, staffId, DataFiles.CUSTOM_REASON, error -> result(source, error));
        return 1;
    }

    /** In game, /pban <player>: the reasons as chat buttons (what the Bukkit menu shows); a click applies it. */
    private void listReasons(CommandSourceStack source, String label, String target) {
        send(source, Lang.t("&bPunire &f", "&bPunish &f") + target + Lang.t(" &8- clicca un motivo:", " &8- click a reason:"));
        for (PunishReason reason : records.reasons()) {
            String key = records.key(target, onlineId(target));
            long next = records.nextDuration(key, reason);
            int times = records.countFor(key, reason.getId());
            String what = reason.getType() == PunishReason.Type.BAN ? "Ban " + ToolText.duration(next)
                    : reason.getType().label();
            String hover = "&f" + reason.getName() + "\n&7" + what + "\n&7" + Lang.t("Motivo: &f", "Reason: &f")
                    + reason.getReason() + (times > 0 ? Lang.t("\n&8Gia' punito ", "\n&8Already punished ") + times
                    + Lang.t(" volte per questo motivo", " times for this reason") : "");
            MutableComponent line = Component.literal(FabricPlatform.colors("  "))
                    .append(button(reason.getType().color + "[" + reason.getName() + "] &7" + what,
                            "/" + label + " " + target + " " + reason.getId(), hover));
            source.sendSystemMessage(line);
        }
        if (Perms.has(source, "prisma.ban")) {
            send(source, Lang.t("&8Ban inventato: &7/", "&8Custom ban: &7/") + label + " " + target
                    + Lang.t(" <durata> [motivo]", " <duration> [reason]"));
        }
    }

    private int kick(CommandContext<CommandSourceStack> ctx, String reason) {
        CommandSourceStack source = ctx.getSource();
        result(source, kick(StringArgumentType.getString(ctx, "player"), reason, staffName(source), staffId(source),
                DataFiles.CUSTOM_REASON));
        return 1;
    }

    // =====================================================================
    //  punishing (main thread)
    // =====================================================================

    /** A preset reason: ban with the duration of this repeat offence, kick, or warning. */
    void apply(String target, PunishReason reason, String staff, UUID staffId, Consumer<String> done) {
        switch (reason.getType()) {
            case KICK -> done.accept(kick(target, reason.getReason(), staff, staffId, reason.getId()));
            case WARNING -> done.accept(warn(target, reason.getReason(), staff, staffId, reason.getId()));
            default -> ban(target, reason.getReason(),
                    records.nextDuration(records.key(target, onlineId(target)), reason), staff, staffId,
                    reason.getId(), done);
        }
    }

    /**
     * Ban; {@code duration} 0 = permanent. {@code done} gets null if it worked, otherwise the error. An offline
     * name the history does not know is looked up on the async pool (it may ask Mojang), then banned on the main
     * thread.
     */
    void ban(String target, String reason, long duration, String staff, UUID staffId, String reasonId,
             Consumer<String> done) {
        MinecraftServer server = mod.server();
        if (server == null) {
            done.accept(Lang.t("Server non pronto.", "Server not ready."));
            return;
        }
        ServerPlayer online = server.getPlayerList().getPlayerByName(target);
        String error = immune(online);
        if (error != null) {
            done.accept(error);
            return;
        }
        String name = online != null ? online.getGameProfile().name() : target;
        if (useExternal(name)) {
            String command = duration > 0L ? records.externalCommand("tempban") : records.externalCommand("ban");
            String failed = dispatch(command, name, reason, duration);
            if (failed == null) {
                afterBan(name, online != null ? online.getUUID() : records.knownUuid(name), reason, duration, staff,
                        staffId, reasonId);
            }
            done.accept(failed);
            return;
        }
        if (online != null) {
            done.accept(banProfile(online.nameAndId(), online, reason, duration, staff, staffId, reasonId));
            return;
        }
        UUID known = records.knownUuid(name);
        if (known != null) {
            done.accept(banProfile(new NameAndId(known, name), null, reason, duration, staff, staffId, reasonId));
            return;
        }
        // never seen by PrismaAC: the server's name cache (it may ask Mojang, so not on the main thread)
        mod.platform().runAsync(() -> {
            Optional<NameAndId> found;
            try {
                found = server.services().nameToIdCache().get(name);
            } catch (RuntimeException failed) {
                found = Optional.empty();
            }
            Optional<NameAndId> profile = found;
            mod.platform().runSync(() -> done.accept(profile.isEmpty()
                    ? Lang.t("Giocatore sconosciuto: ", "Unknown player: ") + name
                    + Lang.t(" (nessun account con questo nome).", " (no account with this name).")
                    : banProfile(profile.get(), server.getPlayerList().getPlayer(profile.get().id()), reason,
                    duration, staff, staffId, reasonId)));
        });
    }

    private String banProfile(NameAndId profile, ServerPlayer online, String reason, long duration, String staff,
                              UUID staffId, String reasonId) {
        MinecraftServer server = mod.server();
        if (server == null) {
            return Lang.t("Server non pronto.", "Server not ready.");
        }
        long expiresAt = duration > 0L ? System.currentTimeMillis() + duration : 0L;
        UserBanList bans = server.getPlayerList().getBans();
        bans.add(new UserBanListEntry(profile, new Date(), "PrismaAC:" + staff,
                expiresAt > 0L ? new Date(expiresAt) : null, reason));
        try {
            bans.save();
        } catch (Exception failed) {
            mod.logger().warning("Cannot save banned-players.json: " + failed);
        }
        if (online != null) {
            mod.freeze().markRemoved(online); // a frozen player banned by the staff is not running away
            online.connection.disconnect(FabricPlatform.text(
                    records.banScreen(reason, ToolText.duration(duration), expiresAt, staff)));
        }
        afterBan(profile.name(), profile.id(), reason, duration, staff, staffId, reasonId);
        return null;
    }

    private void afterBan(String name, UUID uuid, String reason, long duration, String staff, UUID staffId,
                          String reasonId) {
        String durationText = ToolText.duration(duration);
        markPunished(name);
        records.record(records.key(name, uuid), name, staff, "BAN", durationText, reasonId, reason);
        StaffAudit.log(staff, staffId, StaffAudit.BAN, name, durationText + ": " + reason);
        announce(name, staff, PunishReason.Type.BAN, reason, durationText);
    }

    String kick(String target, String reason, String staff, UUID staffId, String reasonId) {
        MinecraftServer server = mod.server();
        ServerPlayer online = server == null ? null : server.getPlayerList().getPlayerByName(target);
        if (online == null) {
            return target + Lang.t(" non e' online.", " is not online.");
        }
        String error = immune(online);
        if (error != null) {
            return error;
        }
        String name = online.getGameProfile().name();
        if (useExternal(name)) {
            String failed = dispatch(records.externalCommand("kick"), name, reason, 0L);
            if (failed != null) {
                return failed;
            }
        } else {
            mod.freeze().markRemoved(online);
            online.connection.disconnect(FabricPlatform.text(records.message("kick-screen")
                    .replace("%reason%", reason).replace("%staff%", staff).replace("|", "\n")));
        }
        markPunished(name);
        records.record(records.key(name, online.getUUID()), name, staff, "KICK", "-", reasonId, reason);
        StaffAudit.log(staff, staffId, StaffAudit.KICK, name, reason);
        announce(name, staff, PunishReason.Type.KICK, reason, "-");
        return null;
    }

    String warn(String target, String reason, String staff, UUID staffId, String reasonId) {
        MinecraftServer server = mod.server();
        ServerPlayer online = server == null ? null : server.getPlayerList().getPlayerByName(target);
        if (online == null) {
            return target + Lang.t(" non e' online: l'avviso deve leggerlo.", " is not online: they have to read the warning.");
        }
        String name = online.getGameProfile().name();
        online.sendSystemMessage(FabricPlatform.text(records.message("warning").replace("%reason%", reason)
                .replace("%staff%", staff)));
        online.connection.send(new ClientboundSetTitlesAnimationPacket(10, 80, 20));
        online.connection.send(new ClientboundSetTitleTextPacket(FabricPlatform.text(Lang.t("&c&lAVVISO", "&c&lWARNING"))));
        online.connection.send(new ClientboundSetSubtitleTextPacket(FabricPlatform.text("&f" + reason)));
        records.record(records.key(name, online.getUUID()), name, staff, PunishReason.Type.WARNING.name(), "-", reasonId, reason);
        StaffAudit.log(staff, staffId, StaffAudit.WARN, name, reason);
        notifyStaff(name, staff, PunishReason.Type.WARNING, reason, "-");
        return null;
    }

    String unban(String target, String staff, UUID staffId) {
        MinecraftServer server = mod.server();
        if (server == null) {
            return Lang.t("Server non pronto.", "Server not ready.");
        }
        if (useExternal(target)) {
            String failed = dispatch(records.externalCommand("unban"), target, "", 0L);
            if (failed != null) {
                return failed;
            }
        } else {
            UserBanList bans = server.getPlayerList().getBans();
            UserBanListEntry found = null;
            for (UserBanListEntry entry : bans.getEntries()) {
                NameAndId user = entry.getUser();
                if (user != null && user.name() != null && user.name().equalsIgnoreCase(target) && !entry.hasExpired()) {
                    found = entry;
                    break;
                }
            }
            if (found == null) {
                return target + Lang.t(" non risulta bannato.", " does not appear to be banned.");
            }
            bans.remove(found.getUser());
            try {
                bans.save();
            } catch (Exception failed) {
                mod.logger().warning("Cannot save banned-players.json: " + failed);
            }
        }
        String key = records.key(target, null);
        records.revokeLastBan(key);
        records.record(key, target, staff, "UNBAN", "-", "unban", Lang.t("Ban tolto", "Ban lifted"));
        StaffAudit.log(staff, staffId, StaffAudit.UNBAN, target, "");
        String line = ToolText.PREFIX + "&f" + target + Lang.t(" &asbannato da &f", " &aunbanned by &f") + staff;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (Perms.has(player, "prisma.punish")) {
                player.sendSystemMessage(FabricPlatform.text(line));
            }
        }
        mod.logger().info(target + Lang.t(" sbannato da ", " unbanned by ") + staff);
        return null;
    }

    // =====================================================================
    //  internals
    // =====================================================================

    private String immune(ServerPlayer online) {
        if (online != null && Perms.has(online, "prisma.immune")) {
            return online.getGameProfile().name() + Lang.t(" e' protetto (prisma.immune): non puo' essere punito.",
                    " is protected (prisma.immune): cannot be punished.");
        }
        return null;
    }

    /** External commands only with a name that is safe in a console command (no "@a" on offline servers). */
    private boolean useExternal(String name) {
        if (!records.isExternalCommands()) {
            return false;
        }
        if (ConsoleCommands.safeName(name)) {
            return true;
        }
        mod.logger().warning(Lang.t("[sicurezza] il nome \"", "[security] the name \"") + ConsoleCommands.printable(name)
                + Lang.t("\" non si puo' mettere in un comando della console: uso la ban list di Minecraft.",
                "\" cannot be put in a console command: using Minecraft's ban list."));
        return false;
    }

    /** Runs another mod's command from the console. @return null if ok, otherwise the error. */
    private String dispatch(String command, String name, String reason, long duration) {
        MinecraftServer server = mod.server();
        if (server == null) {
            return Lang.t("Server non pronto.", "Server not ready.");
        }
        if (command == null || command.isBlank()) {
            return Lang.t("Nessun comando impostato per questa azione (punishments.yml, external-commands).",
                    "No command set for this action (punishments.yml, external-commands).");
        }
        if (dispatching) {
            return Lang.t("Il comando esterno richiama PrismaAC: usa il comando dell'altra mod.",
                    "The external command calls PrismaAC again: use the other mod's command.");
        }
        String withName = ConsoleCommands.withPlayer(command, name, mod.logger(), Lang.t("comando esterno", "external command"));
        if (withName == null) {
            return Lang.t("Il nome '", "The name '") + name + Lang.t("' non si puo' mettere in un comando della console.",
                    "' cannot be put in a console command.");
        }
        String line = withName.replace("%reason%", reason).replace("%duration%", Durations.shortForm(duration));
        if (line.startsWith("/")) {
            line = line.substring(1);
        }
        dispatching = true;
        try {
            server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), line);
        } catch (RuntimeException error) {
            return Lang.t("Il comando '/", "The command '/") + line + Lang.t("' non e' andato a buon fine.", "' failed.");
        } finally {
            dispatching = false;
        }
        return null;
    }

    private void markPunished(String name) {
        long now = System.currentTimeMillis();
        lastPunished.put(name.toLowerCase(Locale.ROOT), now);
        if (lastPunished.size() > 500) {
            lastPunished.values().removeIf(t -> now - t > 60_000L);
        }
    }

    private void announce(String name, String staff, PunishReason.Type type, String reason, String duration) {
        notifyStaff(name, staff, type, reason, duration);
        MinecraftServer server = mod.server();
        if (server != null && records.isPublicBroadcast()) {
            Component line = FabricPlatform.text(records.message("public").replace("%player%", name)
                    .replace("%reason%", reason).replace("%duration%", duration));
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                player.sendSystemMessage(line);
            }
        }
    }

    private void notifyStaff(String name, String staff, PunishReason.Type type, String reason, String duration) {
        String line = records.message("staff").replace("%player%", name).replace("%staff%", staff)
                .replace("%type%", type.label()).replace("%reason%", reason).replace("%duration%", duration);
        MinecraftServer server = mod.server();
        if (server != null) {
            Component text = FabricPlatform.text(line);
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (Perms.has(player, "prisma.punish")) {
                    player.sendSystemMessage(text);
                }
            }
        }
        mod.logger().info(line.replaceAll("&[0-9a-fk-or]", ""));
    }

    private UUID onlineId(String name) {
        MinecraftServer server = mod.server();
        ServerPlayer online = server == null ? null : server.getPlayerList().getPlayerByName(name);
        return online == null ? null : online.getUUID();
    }

    private String reasonIds() {
        List<String> ids = new ArrayList<>();
        for (PunishReason reason : records.reasons()) {
            ids.add(reason.getId());
        }
        return String.join(", ", ids);
    }

    private static String staffName(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        return player == null ? "Console" : player.getGameProfile().name();
    }

    private static UUID staffId(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        return player == null ? null : player.getUUID();
    }

    private static void result(CommandSourceStack source, String error) {
        if (error != null) {
            send(source, ToolText.PREFIX + "&c" + error);
        } else if (source.getPlayer() == null || !Perms.has(source, "prisma.punish")) {
            // in-game staff already see the staff notification
            send(source, ToolText.PREFIX + Lang.t("&aFatto.", "&aDone."));
        }
    }

    private static int usage(CommandContext<CommandSourceStack> ctx, String text) {
        send(ctx.getSource(), text);
        return 0;
    }

    private static void send(CommandSourceStack source, String text) {
        source.sendSystemMessage(FabricPlatform.text(text));
    }

    private static MutableComponent button(String label, String command, String hoverText) {
        Component hover = FabricPlatform.text(hoverText);
        return Component.literal(FabricPlatform.colors(label)).withStyle(style -> style
                .withClickEvent(new ClickEvent.RunCommand(command))
                .withHoverEvent(new HoverEvent.ShowText(hover)));
    }

    private static CompletableFuture<Suggestions> onlineNames(CommandContext<CommandSourceStack> ctx,
                                                              SuggestionsBuilder builder) {
        String typed = builder.getRemaining().toLowerCase(Locale.ROOT);
        for (ServerPlayer p : ctx.getSource().getServer().getPlayerList().getPlayers()) {
            String name = p.getGameProfile().name();
            if (name.toLowerCase(Locale.ROOT).startsWith(typed)) {
                builder.suggest(name);
            }
        }
        return builder.buildFuture();
    }

    private CompletableFuture<Suggestions> bannedNames(CommandContext<CommandSourceStack> ctx, SuggestionsBuilder builder) {
        String typed = builder.getRemaining().toLowerCase(Locale.ROOT);
        for (UserBanListEntry entry : ctx.getSource().getServer().getPlayerList().getBans().getEntries()) {
            NameAndId user = entry.getUser();
            if (user != null && user.name() != null && user.name().toLowerCase(Locale.ROOT).startsWith(typed)) {
                builder.suggest(user.name());
            }
        }
        return builder.buildFuture();
    }
}
