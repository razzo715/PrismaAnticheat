package dev.prisma.ac.fabric;

import dev.prisma.ac.platform.StaffRoster;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.log.FlagLog;
import dev.prisma.ac.log.StaffAudit;
import dev.prisma.ac.log.ToolText;
import dev.prisma.ac.math.MathUtil;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntFunction;

/**
 * /prisma on Fabric: alerts, debug, info, reload, settings, version, staff, and the staff tools logs, stats, exempt,
 * physics, esp (their text is shared with the Bukkit plugin through {@link ToolText}).
 */
final class FabricCommands {

    /** flags per page of /prisma logs, as on Bukkit */
    private static final int LOGS_PAGE = 10;
    /** entities listed by /prisma esp, as on Bukkit */
    private static final int ESP_LINES = 14;
    /** the checks' names, from the code (suggestions) */
    private static volatile List<String> checkNames;

    private static final SuggestionProvider<CommandSourceStack> ONLINE = (c, b) -> {
        for (ServerPlayer p : c.getSource().getServer().getPlayerList().getPlayers()) {
            b.suggest(p.getGameProfile().name());
        }
        return b.buildFuture();
    };

    private FabricCommands() {
    }

    static void register(CommandDispatcher<CommandSourceStack> dispatcher, PrismaFabric mod) {
        dispatcher.register(Commands.literal("prisma")
                .requires(source -> Perms.has(source, "prisma.admin"))
                .executes(ctx -> help(ctx))
                .then(Commands.literal("alerts").executes(ctx -> alerts(ctx, mod)))
                .then(Commands.literal("reload").executes(ctx -> reload(ctx, mod)))
                .then(Commands.literal("settings").executes(ctx -> settings(ctx, mod)))
                .then(Commands.literal("staff")
                        .requires(Perms::isOperator)
                        .executes(ctx -> staffList(ctx, mod))
                        .then(Commands.literal("list").executes(ctx -> staffList(ctx, mod)))
                        .then(Commands.literal("add")
                                .then(Commands.argument("player", StringArgumentType.word())
                                        .suggests((c, b) -> {
                                            for (ServerPlayer p : c.getSource().getServer().getPlayerList().getPlayers()) {
                                                b.suggest(p.getGameProfile().name());
                                            }
                                            return b.buildFuture();
                                        })
                                        .executes(ctx -> staffAdd(ctx, mod))))
                        .then(Commands.literal("remove")
                                .then(Commands.argument("player", StringArgumentType.word())
                                        .suggests((c, b) -> {
                                            for (StaffRoster.Member m : mod.staff().list()) {
                                                b.suggest(m.name());
                                            }
                                            return b.buildFuture();
                                        })
                                        .executes(ctx -> staffRemove(ctx, mod)))))
                .then(Commands.literal("impostazioni").executes(ctx -> settings(ctx, mod)))
                .then(Commands.literal("gui").executes(ctx -> settings(ctx, mod)))
                .then(Commands.literal("menu").executes(ctx -> settings(ctx, mod)))
                .then(Commands.literal("version").executes(ctx -> version(ctx)))
                .then(logsNode("logs", mod))
                .then(logsNode("log", mod))
                .then(logsNode("storico", mod))
                .then(statsNode("stats", mod))
                .then(statsNode("statistiche", mod))
                .then(exemptNode("exempt", mod))
                .then(exemptNode("esenta", mod))
                .then(physicsNode("physics", mod))
                .then(physicsNode("fisica", mod))
                .then(auditNode("audit", mod))
                .then(auditNode("registro", mod))
                .then(Commands.literal("esp")
                        .executes(ctx -> usage(ctx, Lang.t("&cUso: /prisma esp <giocatore>", "&cUsage: /prisma esp <player>")))
                        .then(Commands.argument("player", StringArgumentType.word())
                                .suggests(ONLINE)
                                .executes(ctx -> esp(ctx, mod))))
                .then(Commands.literal("debug")
                        .then(Commands.argument("player", StringArgumentType.word())
                                .suggests((c, b) -> {
                                    for (ServerPlayer p : c.getSource().getServer().getPlayerList().getPlayers()) {
                                        b.suggest(p.getGameProfile().name());
                                    }
                                    return b.buildFuture();
                                })
                                .executes(ctx -> debug(ctx, mod))))
                .then(Commands.literal("info")
                        .then(Commands.argument("player", StringArgumentType.word())
                                .suggests((c, b) -> {
                                    for (ServerPlayer p : c.getSource().getServer().getPlayerList().getPlayers()) {
                                        b.suggest(p.getGameProfile().name());
                                    }
                                    return b.buildFuture();
                                })
                                .executes(ctx -> info(ctx, mod)))));
    }

    private static void send(CommandSourceStack source, String text) {
        source.sendSystemMessage(FabricPlatform.text(text));
    }

    private static int help(CommandContext<CommandSourceStack> ctx) {
        send(ctx.getSource(), "&bPrismaAC &7(Fabric) &8- &f/prisma alerts&7, &f/prisma debug <" + Lang.t("giocatore", "player")
                + ">&7, &f/prisma info <" + Lang.t("giocatore", "player") + ">&7, &f/prisma reload&7, &f/prisma settings&7, &f/prisma staff&7, &f/prisma version");
        send(ctx.getSource(), Lang.t("&b/prisma logs <giocatore> [check|categoria] [pagina] &8- &7storico dei flag, anche offline",
                "&b/prisma logs <player> [check|category] [page] &8- &7flag history, offline players too"));
        send(ctx.getSource(), Lang.t("&b/prisma stats [1h|6h|24h] &8- &7quanti giocatori segnala ogni check (taratura)",
                "&b/prisma stats [1h|6h|24h] &8- &7how many players each check flags (tuning)"));
        send(ctx.getSource(), Lang.t("&b/prisma exempt <giocatore> <check|*> <s> &8- &7esenzione a tempo",
                "&b/prisma exempt <player> <check|*> <s> &8- &7timed exemption"));
        send(ctx.getSource(), Lang.t("&b/prisma fisica <giocatore> &8- &7il motore esatto: tick giudicati, scarti, perche' non giudica",
                "&b/prisma physics <player> &8- &7the exact engine: judged ticks, offsets, why it doesn't judge"));
        send(ctx.getSource(), Lang.t("&b/prisma esp <giocatore> &8- &7cosa decide l'anti-ESP per le entita' vicine",
                "&b/prisma esp <player> &8- &7what the anti-ESP decides for the entities nearby"));
        send(ctx.getSource(), Lang.t("&b/prisma registro [staff|giocatore|azione] &8- &7chi dello staff ha fatto cosa",
                "&b/prisma audit [staff|player|action] &8- &7who in the staff did what"));
        return 1;
    }

    private static int usage(CommandContext<CommandSourceStack> ctx, String text) {
        send(ctx.getSource(), text);
        return 0;
    }

    // ------------------------------------------------------------------
    // the staff tools: logs, stats, exempt, physics, esp
    // ------------------------------------------------------------------

    private static LiteralArgumentBuilder<CommandSourceStack> logsNode(String name, PrismaFabric mod) {
        return Commands.literal(name)
                .executes(ctx -> usage(ctx, ToolText.logsUsage()))
                .then(Commands.argument("player", StringArgumentType.word())
                        .suggests(ONLINE)
                        .executes(ctx -> logs(ctx, mod, new String[0]))
                        .then(Commands.argument("filter", StringArgumentType.greedyString())
                                .suggests((c, b) -> suggestWords(b, i -> i == 0 ? checkNames() : List.of()))
                                .executes(ctx -> logs(ctx, mod, words(StringArgumentType.getString(ctx, "filter"))))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> statsNode(String name, PrismaFabric mod) {
        return Commands.literal(name)
                .executes(ctx -> stats(ctx, mod, null))
                .then(Commands.argument("window", StringArgumentType.word())
                        .suggests((c, b) -> suggestWords(b, i -> List.of("1h", "6h", "24h")))
                        .executes(ctx -> stats(ctx, mod, StringArgumentType.getString(ctx, "window"))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> exemptNode(String name, PrismaFabric mod) {
        // what and seconds in one greedy argument: "*" is not a valid unquoted word for brigadier
        return Commands.literal(name)
                .executes(ctx -> usage(ctx, ToolText.exemptUsage()))
                .then(Commands.argument("player", StringArgumentType.word())
                        .suggests(ONLINE)
                        .executes(ctx -> exempt(ctx, mod, new String[0]))
                        .then(Commands.argument("what", StringArgumentType.greedyString())
                                .suggests((c, b) -> suggestWords(b, i -> {
                                    if (i == 0) {
                                        List<String> out = new ArrayList<>(List.of("*", "off", "movement", "combat", "aim"));
                                        out.addAll(checkNames());
                                        return out;
                                    }
                                    return i == 1 ? List.of("1", "3", "5", "10") : List.of();
                                }))
                                .executes(ctx -> exempt(ctx, mod, words(StringArgumentType.getString(ctx, "what"))))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> auditNode(String name, PrismaFabric mod) {
        return Commands.literal(name)
                .executes(ctx -> audit(ctx, mod, new String[0]))
                .then(Commands.argument("filter", StringArgumentType.greedyString())
                        .suggests((c, b) -> suggestWords(b, i -> {
                            if (i != 0) {
                                return List.of();
                            }
                            List<String> out = new ArrayList<>(StaffAudit.ACTIONS);
                            for (ServerPlayer p : c.getSource().getServer().getPlayerList().getPlayers()) {
                                out.add(p.getGameProfile().name());
                            }
                            return out;
                        }))
                        .executes(ctx -> audit(ctx, mod, words(StringArgumentType.getString(ctx, "filter")))));
    }

    /** /prisma audit: the staff log, filtered by who acted, the target or the action. */
    private static int audit(CommandContext<CommandSourceStack> ctx, PrismaFabric mod, String[] rest) {
        CommandSourceStack source = ctx.getSource();
        StaffAudit log = mod.audit();
        if (log == null) {
            send(source, Lang.t("&cNon disponibile.", "&cNot available."));
            return 0;
        }
        if (!log.isEnabled()) {
            send(source, StaffAudit.off()); // what was written before stays readable
        }
        StaffAudit.Query query = StaffAudit.parseQuery(rest, 0);
        log.query(query.filter(), query.page(), LOGS_PAGE).whenComplete((page, error) ->
                mod.platform().runSync(() -> {
                    if (error != null) {
                        send(source, StaffAudit.error(error));
                        return;
                    }
                    send(source, StaffAudit.header(page));
                    String empty = StaffAudit.empty(page);
                    if (empty != null) {
                        send(source, empty);
                    }
                    for (StaffAudit.Entry e : page.entries()) {
                        send(source, StaffAudit.line(e));
                    }
                    List<ToolText.Button> nav = StaffAudit.nav(page);
                    if (!nav.isEmpty()) {
                        MutableComponent line = chat("");
                        for (ToolText.Button b : nav) {
                            line.append(button(b));
                        }
                        source.sendSystemMessage(line);
                    }
                }));
        return 1;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> physicsNode(String name, PrismaFabric mod) {
        return Commands.literal(name)
                .executes(ctx -> usage(ctx, ToolText.physicsUsage()))
                .then(Commands.argument("player", StringArgumentType.word())
                        .suggests(ONLINE)
                        .executes(ctx -> physics(ctx, mod)));
    }

    /** /prisma logs: online players by UUID, offline ones by the names the flag history remembers. */
    private static int logs(CommandContext<CommandSourceStack> ctx, PrismaFabric mod, String[] rest) {
        CommandSourceStack source = ctx.getSource();
        FlagLog log = mod.flagLog();
        String name = StringArgumentType.getString(ctx, "player");
        ServerPlayer online = source.getServer().getPlayerList().getPlayerByName(name);
        UUID uuid = online != null ? online.getUUID() : log == null ? null : log.uuidOf(name);
        if (log == null || uuid == null) {
            send(source, ToolText.logsUnknown(name));
            return 0;
        }
        ToolText.LogsQuery query = ToolText.logsQuery(rest, 0);
        String check = query.check();
        log.query(uuid, check, query.page(), LOGS_PAGE).whenComplete((page, error) ->
                mod.platform().runSync(() -> {
                    if (error != null) {
                        send(source, ToolText.logsError(error));
                        return;
                    }
                    printLogs(source, page, check);
                }));
        return 1;
    }

    private static void printLogs(CommandSourceStack source, FlagLog.Page page, String check) {
        send(source, ToolText.logsHeader(page, check));
        String summary = ToolText.logsSummary(page, check);
        if (summary != null) {
            send(source, summary);
        }
        List<ToolText.Button> checks = ToolText.logsChecks(page);
        if (!checks.isEmpty()) {
            MutableComponent line = chat(ToolText.logsChecksLabel());
            for (ToolText.Button b : checks) {
                line.append(button(b));
            }
            source.sendSystemMessage(line);
        }
        for (FlagLog.Entry e : page.entries()) {
            MutableComponent hover = chat(ToolText.logsEntryHover(e));
            source.sendSystemMessage(chat(ToolText.logsEntry(e))
                    .withStyle(style -> style.withHoverEvent(new HoverEvent.ShowText(hover))));
        }
        List<ToolText.Button> nav = ToolText.logsNav(page, check);
        if (!nav.isEmpty()) {
            MutableComponent line = chat("");
            for (ToolText.Button b : nav) {
                line.append(button(b));
            }
            source.sendSystemMessage(line);
        }
    }

    /** {@code &} colors to a chat component that can take click and hover events. */
    private static MutableComponent chat(String withAmpersands) {
        return Component.literal(FabricPlatform.colors(withAmpersands));
    }

    /** A clickable piece of chat: runs the command, shows the text on hover. */
    private static MutableComponent button(ToolText.Button b) {
        MutableComponent hover = chat(b.hover());
        return chat(b.label()).withStyle(style -> style
                .withClickEvent(new ClickEvent.RunCommand(b.command()))
                .withHoverEvent(new HoverEvent.ShowText(hover)));
    }

    /** /prisma stats: as text, in game too (the Bukkit plugin opens a menu for players). */
    private static int stats(CommandContext<CommandSourceStack> ctx, PrismaFabric mod, String window) {
        if (mod.flagStats() == null) {
            send(ctx.getSource(), Lang.t("&cNon disponibile.", "&cNot available."));
            return 0;
        }
        for (String line : ToolText.stats(mod.flagStats(), ToolText.window(window), System.currentTimeMillis(),
                mod.statsWarnPercent())) {
            send(ctx.getSource(), line);
        }
        return 1;
    }

    private static int exempt(CommandContext<CommandSourceStack> ctx, PrismaFabric mod, String[] rest) {
        ServerPlayer player = ctx.getSource().getServer().getPlayerList()
                .getPlayerByName(StringArgumentType.getString(ctx, "player"));
        PlayerData data = target(ctx, mod);
        if (data == null || player == null) {
            return 0;
        }
        ServerPlayer actor = ctx.getSource().getPlayer();
        send(ctx.getSource(), ToolText.exempt(data, player.getGameProfile().name(), rest.length > 0 ? rest[0] : null,
                rest.length > 1 ? rest[1] : null, dev.prisma.ac.util.Clock.millis(), ctx.getSource().getTextName(),
                actor == null ? null : actor.getUUID()));
        return 1;
    }

    /** An action of whoever ran the command (a player or the console), for the staff log. */
    private static void audit(CommandSourceStack source, String action, String target, String detail) {
        ServerPlayer actor = source.getPlayer();
        StaffAudit.log(source.getTextName(), actor == null ? null : actor.getUUID(), action, target, detail);
    }

    private static int physics(CommandContext<CommandSourceStack> ctx, PrismaFabric mod) {
        PlayerData data = target(ctx, mod);
        if (data == null) {
            return 0;
        }
        for (String line : ToolText.physics(data)) {
            send(ctx.getSource(), line);
        }
        return 1;
    }

    private static int esp(CommandContext<CommandSourceStack> ctx, PrismaFabric mod) {
        MinecraftServer server = ctx.getSource().getServer();
        ServerPlayer viewer = server.getPlayerList().getPlayerByName(StringArgumentType.getString(ctx, "player"));
        if (viewer == null) {
            send(ctx.getSource(), Lang.t("&cGiocatore non trovato.", "&cPlayer not found."));
            return 0;
        }
        for (String line : mod.visibility().diagnose(viewer, ESP_LINES)) {
            send(ctx.getSource(), line);
        }
        return 1;
    }

    /** The words of a greedy argument. */
    private static String[] words(String text) {
        String trimmed = text.trim();
        return trimmed.isEmpty() ? new String[0] : trimmed.split("\\s+");
    }

    /** Suggestions for the word being typed in a greedy argument; {@code options} gets its index (from 0). */
    private static CompletableFuture<Suggestions> suggestWords(SuggestionsBuilder builder,
                                                               IntFunction<List<String>> options) {
        String typed = builder.getRemaining();
        int cut = typed.lastIndexOf(' ') + 1;
        int index = words(typed.substring(0, cut)).length;
        String prefix = typed.substring(cut).toLowerCase(Locale.ROOT);
        SuggestionsBuilder word = builder.createOffset(builder.getStart() + cut);
        for (String option : options.apply(index)) {
            if (option.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                word.suggest(option);
            }
        }
        return word.buildFuture();
    }

    /** The checks' names, from the code (as the settings menu lists them). */
    private static List<String> checkNames() {
        List<String> names = checkNames;
        if (names == null) {
            Set<String> seen = new LinkedHashSet<>();
            try {
                for (Check check : new PlayerData(new UUID(0L, 2L), "suggestions").getChecks()) {
                    seen.add(check.getName());
                }
            } catch (Throwable error) {
                // no suggestions: the commands still work
            }
            names = List.copyOf(seen);
            checkNames = names;
        }
        return names;
    }

    private static int alerts(CommandContext<CommandSourceStack> ctx, PrismaFabric mod) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null) {
            send(ctx.getSource(), Lang.t("&7La console vede sempre gli alert nel log.", "&7The console always sees the alerts in the log."));
            return 1;
        }
        boolean on = mod.alerts().toggle(player.getUUID());
        send(ctx.getSource(), on ? Lang.t("&aAlert attivi.", "&aAlerts on.") : Lang.t("&cAlert disattivati.", "&cAlerts off."));
        return 1;
    }

    private static int reload(CommandContext<CommandSourceStack> ctx, PrismaFabric mod) {
        mod.reload();
        audit(ctx.getSource(), StaffAudit.RELOAD, "-", "");
        send(ctx.getSource(), Lang.t("&aconfig.yml ricaricato.", "&aconfig.yml reloaded."));
        return 1;
    }

    private static int staffList(CommandContext<CommandSourceStack> ctx, PrismaFabric mod) {
        java.util.List<StaffRoster.Member> members = mod.staff().list();
        send(ctx.getSource(), Lang.t("&bStaff PrismaAC &7(nominati da un op): &f", "&bPrismaAC staff &7(appointed by an op): &f")
                + members.size());
        for (StaffRoster.Member m : members) {
            send(ctx.getSource(), "&8- &f" + m.name() + Lang.t(" &7da ", " &7by ") + m.by() + " &8" + m.since());
        }
        send(ctx.getSource(), Lang.t("&7/prisma staff add <giocatore> &8| &7/prisma staff remove <giocatore>",
                "&7/prisma staff add <player> &8| &7/prisma staff remove <player>"));
        return 1;
    }

    private static int staffAdd(CommandContext<CommandSourceStack> ctx, PrismaFabric mod) {
        String name = StringArgumentType.getString(ctx, "player");
        ServerPlayer target = ctx.getSource().getServer().getPlayerList().getPlayerByName(name);
        if (target == null) {
            send(ctx.getSource(), Lang.t("&cIl giocatore deve essere online.", "&cThe player must be online."));
            return 0;
        }
        if (!mod.staff().add(target.getUUID(), target.getGameProfile().name(), ctx.getSource().getTextName())) {
            send(ctx.getSource(), "&e" + target.getGameProfile().name() + Lang.t(" &7e' gia' staff.", " &7is already staff."));
            return 1;
        }
        audit(ctx.getSource(), StaffAudit.STAFF_ADD, target.getGameProfile().name(), "");
        // the client learns the commands it may now use
        ctx.getSource().getServer().getCommands().sendCommands(target);
        if (mod.settings().isAlertsByDefault()) {
            mod.alerts().add(target.getUUID());
        }
        send(ctx.getSource(), "&a" + target.getGameProfile().name() + Lang.t(" &7ora e' staff di PrismaAC (alert, menu, info, debug), senza op.",
                " &7is now PrismaAC staff (alerts, menu, info, debug), without op."));
        target.sendSystemMessage(FabricPlatform.text(Lang.t("&bSei stato nominato staff di PrismaAC. &7Prova &f/prisma",
                "&bYou are now PrismaAC staff. &7Try &f/prisma")));
        return 1;
    }

    private static int staffRemove(CommandContext<CommandSourceStack> ctx, PrismaFabric mod) {
        String name = StringArgumentType.getString(ctx, "player");
        ServerPlayer target = ctx.getSource().getServer().getPlayerList().getPlayerByName(name);
        StaffRoster.Member removed = mod.staff().remove(target == null ? null : target.getUUID(), name);
        if (removed == null) {
            send(ctx.getSource(), "&e" + name + Lang.t(" &7non e' nello staff.", " &7is not staff."));
            return 0;
        }
        audit(ctx.getSource(), StaffAudit.STAFF_REMOVE, removed.name(), "");
        if (target != null) {
            ctx.getSource().getServer().getCommands().sendCommands(target);
            if (!Perms.has(target, "prisma.admin")) {
                mod.alerts().remove(target.getUUID());
            }
        }
        send(ctx.getSource(), "&a" + removed.name() + Lang.t(" &7non e' piu' staff.", " &7is no longer staff."));
        return 1;
    }

    private static int settings(CommandContext<CommandSourceStack> ctx, PrismaFabric mod) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null) {
            send(ctx.getSource(), Lang.t("&cSolo in gioco.", "&cIn-game only."));
            return 1;
        }
        mod.gui().load();
        new GuiMainMenu(mod, player).open();
        return 1;
    }

    private static int version(CommandContext<CommandSourceStack> ctx) {
        String version = net.fabricmc.loader.api.FabricLoader.getInstance().getModContainer("prismaac")
                .map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse("?");
        send(ctx.getSource(), "&bPrismaAC &f" + version + " &7(Fabric)");
        return 1;
    }

    private static PlayerData target(CommandContext<CommandSourceStack> ctx, PrismaFabric mod) {
        String name = StringArgumentType.getString(ctx, "player");
        ServerPlayer player = ctx.getSource().getServer().getPlayerList().getPlayerByName(name);
        PlayerData data = player == null ? null : mod.dataManager().get(player.getUUID());
        if (data == null) {
            send(ctx.getSource(), Lang.t("&cGiocatore non trovato.", "&cPlayer not found."));
        }
        return data;
    }

    private static int debug(CommandContext<CommandSourceStack> ctx, PrismaFabric mod) {
        PlayerData data = target(ctx, mod);
        ServerPlayer viewer = ctx.getSource().getPlayer();
        if (data == null || viewer == null) {
            return 0;
        }
        if (data.getDebugViewers().remove(viewer.getUUID())) {
            send(ctx.getSource(), Lang.t("&7Debug spento per &f", "&7Debug off for &f") + data.getName());
        } else {
            data.getDebugViewers().add(viewer.getUUID());
            send(ctx.getSource(), Lang.t("&7Debug acceso per &f", "&7Debug on for &f") + data.getName());
        }
        return 1;
    }

    private static int info(CommandContext<CommandSourceStack> ctx, PrismaFabric mod) {
        PlayerData data = target(ctx, mod);
        if (data == null) {
            return 0;
        }
        send(ctx.getSource(), "&8&m--------------------");
        send(ctx.getSource(), "&bPrismaAC &f" + data.getName());
        send(ctx.getSource(), "&7VL: &f" + MathUtil.round(data.getTotalVl(), 1) + Lang.t(" &7(punibile ", " &7(punishable ")
                + MathUtil.round(data.getPunishVl(), 1) + ")");
        send(ctx.getSource(), "&7Ping: &f" + data.getTransactionPing() + " ms");
        int protocol = data.getClientProtocol();
        send(ctx.getSource(), Lang.t("&7Protocollo del client: &f", "&7Client protocol: &f") + (protocol > 0 ? protocol : "?")
                + (data.isPacketTickClient() ? " &8(1.9 - 1.21.1)" : ""));
        send(ctx.getSource(), Lang.t("&7Colpi visti: &f", "&7Hits seen: &f") + data.getHitsSeen());
        send(ctx.getSource(), Lang.t("&7Bedrock: &f", "&7Bedrock: &f") + (data.isBedrockClient() ? Lang.t("si", "yes") : "no"));
        String lang = data.getName().toLowerCase(Locale.ROOT);
        return lang.isEmpty() ? 0 : 1;
    }
}
