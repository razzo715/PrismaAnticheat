package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.staff.PunishReason;
import dev.prisma.ac.staff.StaffPunishments;
import dev.prisma.ac.staff.Text;
import org.bukkit.BanEntry;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;

/**
 * /punish &lt;player&gt;: the preset reasons, custom ban, kick,
 * warning, history, unban and the active tests. Every punishment asks for confirmation.
 */
public final class PunishMenu extends Menu {

    private final Menu parent;
    private final String target;

    public PunishMenu(PrismaPlugin plugin, Player viewer, Menu parent, String target) {
        super(plugin, viewer);
        this.parent = parent;
        Player online = Bukkit.getPlayerExact(target);
        this.target = online != null ? online.getName() : target;
    }

    @Override
    protected String title() {
        return "&8Ban &c" + target + dev.prisma.ac.gui.Lang.t(" &8- scegli", " &8- choose");
    }

    @Override
    protected int rows() {
        return 6;
    }

    @Override
    protected void build() {
        StaffPunishments staff = plugin.getStaff().getPunishments();
        Player online = Bukkit.getPlayerExact(target);
        String by = viewer.getName();

        // --- who it is ---
        List<String> info = new ArrayList<>();
        info.add(online != null ? "&aOnline" : "&7Offline");
        PlayerData data = online == null ? null : plugin.getDataManager().get(online.getUniqueId());
        if (data != null) {
            info.addAll(playerInfo(plugin, data));
        }
        dev.prisma.ac.staff.Banwave wave = plugin.getStaff().getBanwave();
        dev.prisma.ac.staff.BanwaveQueue.Entry queued = wave.find(online != null ? online.getUniqueId() : null, target);
        if (queued != null) {
            info.add("");
            info.add(dev.prisma.ac.gui.Lang.t("&6&lIN CODA PER LA BANWAVE", "&6&lQUEUED FOR THE BANWAVE"));
            info.add("&7" + wave.describe(queued));
            info.add(dev.prisma.ac.gui.Lang.t("&7Ondata: &f", "&7Wave: &f") + (wave.isEnabled() ? wave.nextRunText() : dev.prisma.ac.gui.Lang.t("banwave spenta", "banwave off")));
        }
        BanEntry<?> ban = staff.activeBan(target);
        if (ban != null) {
            info.add("");
            info.add(dev.prisma.ac.gui.Lang.t("&c&lBANNATO", "&c&lBANNED"));
            info.add(dev.prisma.ac.gui.Lang.t("&7Motivo: &f", "&7Reason: &f") + ban.getReason());
            info.add(dev.prisma.ac.gui.Lang.t("&7Scade: &f", "&7Expires: &f") + (ban.getExpiration() == null ? dev.prisma.ac.gui.Lang.t("mai", "never") : Text.formatDate(ban.getExpiration().getTime())));
        }
        List<StaffPunishments.Entry> history = staff.history(target);
        info.add("");
        info.add(dev.prisma.ac.gui.Lang.t("&7Punizioni nello storico: &f", "&7Punishments in history: &f") + history.size());
        // Offline: generic head. getOfflinePlayer(name) can block the server
        // for an online lookup if the name is not in the cache.
        set(4, Items.head(online, "&f&l" + target, info));

        // --- preset reasons ---
        int slot = 9;
        boolean canPunish = viewer.hasPermission("prisma.punish");
        for (PunishReason reason : canPunish ? staff.getReasons() : List.<PunishReason>of()) {
            if (slot > 35) {
                break;
            }
            int previous = staff.countFor(target, reason.getId());
            long duration = staff.nextDuration(target, reason);
            List<String> lore = new ArrayList<>();
            lore.add(reason.getType().color + reason.getType().label()
                    + (reason.getType() == PunishReason.Type.BAN ? " &f" + Text.formatDuration(duration) : ""));
            if (previous > 0) {
                lore.add(dev.prisma.ac.gui.Lang.t("&7Gia' punito per questo: &c", "&7Already punished for this: &c") + previous + (previous == 1 ? dev.prisma.ac.gui.Lang.t(" volta", " time") : dev.prisma.ac.gui.Lang.t(" volte", " times")));
            }
            if (reason.getType() == PunishReason.Type.BAN && reason.getDurations().size() > 1) {
                lore.add(dev.prisma.ac.gui.Lang.t("&8Scala: ", "&8Ladder: ") + reason.getDurationsText());
            }
            lore.add(dev.prisma.ac.gui.Lang.t("&7Testo: &f", "&7Text: &f") + reason.getReason());
            lore.add("");
            lore.add(dev.prisma.ac.gui.Lang.t("&eClick: applica (chiede conferma)", "&eClick: apply (asks for confirmation)"));
            set(slot++, Items.of(reason.getIcon(), "&f" + reason.getName(), lore), click -> {
                String what = reason.getType() == PunishReason.Type.BAN
                        ? "Ban " + Text.formatDuration(duration) : reason.getType().label();
                confirm(what + dev.prisma.ac.gui.Lang.t(" a ", ": ") + target, List.of(dev.prisma.ac.gui.Lang.t("&7Motivo: &f", "&7Reason: &f") + reason.getReason(),
                        "&7" + what), () -> done(staff.apply(target, reason, by)));
            });
        }

        // --- free actions ---
        if (viewer.hasPermission("prisma.ban")) {
            set(37, Items.glow(Items.of("NAME_TAG", dev.prisma.ac.gui.Lang.t("&c&lBan inventato adesso", "&c&lCustom ban"),
                    dev.prisma.ac.gui.Lang.t("&7Non c'e' il motivo giusto qui sopra?", "&7Is the right reason not listed above?"),
                    dev.prisma.ac.gui.Lang.t("&7Scegli la durata con un click e", "&7Pick the duration with a click and"),
                    dev.prisma.ac.gui.Lang.t("&7scrivi il motivo in chat.", "&7type the reason in chat."),
                    "",
                    dev.prisma.ac.gui.Lang.t("&eClick: apri", "&eClick: open")), true), click -> new CustomBanMenu(plugin, viewer, this, target).open());
        }
        if (viewer.hasPermission("prisma.kick")) {
            set(38, Items.of("LEATHER_BOOTS", dev.prisma.ac.gui.Lang.t("&6Espulsione", "&6Kick"),
                    online == null ? dev.prisma.ac.gui.Lang.t("&8Non e' online", "&8Not online") : dev.prisma.ac.gui.Lang.t("&7Motivo scritto da te.", "&7Reason written by you."),
                    "",
                    dev.prisma.ac.gui.Lang.t("&eClick: scrivi il motivo", "&eClick: type the reason")), click -> {
                if (Bukkit.getPlayerExact(target) == null) {
                    viewer.sendMessage(Text.color("&c" + target + dev.prisma.ac.gui.Lang.t(" non e' online.", " is not online.")));
                    return;
                }
                chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Motivo dell'espulsione di ", "Kick reason for ") + target, text ->
                        done(staff.kick(target, text, by, dev.prisma.ac.log.DataFiles.CUSTOM_REASON)), this::open);
            });
        }
        if (canPunish) {
            set(39, Items.of("PAPER", dev.prisma.ac.gui.Lang.t("&eAvviso", "&eWarning"),
                    online == null ? dev.prisma.ac.gui.Lang.t("&8Non e' online", "&8Not online") : dev.prisma.ac.gui.Lang.t("&7Messaggio e titolo al giocatore,", "&7Message and title to the player,"),
                    dev.prisma.ac.gui.Lang.t("&7e resta nello storico.", "&7and it stays in the history."),
                    "",
                    dev.prisma.ac.gui.Lang.t("&eClick: scrivi", "&eClick: write")), click -> {
                if (Bukkit.getPlayerExact(target) == null) {
                    viewer.sendMessage(Text.color("&c" + target + dev.prisma.ac.gui.Lang.t(" non e' online.", " is not online.")));
                    return;
                }
                chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Testo dell'avviso per ", "Warning text for ") + target, text ->
                        done(staff.warn(target, text, by, dev.prisma.ac.log.DataFiles.CUSTOM_REASON)), this::open);
            });
        }

        List<String> recent = new ArrayList<>();
        for (int i = history.size() - 1; i >= 0 && recent.size() < 5; i--) {
            StaffPunishments.Entry entry = history.get(i);
            recent.add("&8" + Text.formatDate(entry.when()) + " " + HistoryMenu.label(entry.type()) + " &7" + entry.reason());
        }
        if (recent.isEmpty()) {
            recent.add(dev.prisma.ac.gui.Lang.t("&7Nessuna punizione.", "&7No punishments."));
        }
        recent.add("");
        recent.add(dev.prisma.ac.gui.Lang.t("&eClick: storico completo", "&eClick: full history"));
        set(40, Items.of("BOOK", dev.prisma.ac.gui.Lang.t("&bStorico", "&bHistory"), recent), click -> new HistoryMenu(plugin, viewer, this, target).open());

        if (ban != null && viewer.hasPermission("prisma.unban")) {
            set(41, Items.of("MILK_BUCKET", dev.prisma.ac.gui.Lang.t("&aSbanna", "&aUnban"), dev.prisma.ac.gui.Lang.t("&7Toglie il ban attivo.", "&7Removes the active ban."), "", dev.prisma.ac.gui.Lang.t("&eClick: sbanna", "&eClick: unban")), click ->
                    confirm(dev.prisma.ac.gui.Lang.t("Sbannare ", "Unban ") + target + "?", List.of(dev.prisma.ac.gui.Lang.t("&7Motivo del ban: &f", "&7Ban reason: &f") + ban.getReason()),
                            () -> done(staff.unban(target, by))));
        }

        if (online != null && viewer.hasPermission("prisma.test")) {
            set(42, Items.of("TOTEM_OF_UNDYING", dev.prisma.ac.gui.Lang.t("&bProva autototem", "&bAutototem test"),
                    dev.prisma.ac.gui.Lang.t("&7Sposta il totem e misura la reazione.", "&7Moves the totem and measures the reaction."),
                    "", dev.prisma.ac.gui.Lang.t("&eClick: avvia", "&eClick: start")), click -> test("autototem"));
            set(43, Items.of("SLIME_BALL", dev.prisma.ac.gui.Lang.t("&bProva knockback", "&bKnockback test"),
                    dev.prisma.ac.gui.Lang.t("&7Una spinta come un colpo, poi misura", "&7A push like a hit, then measures"),
                    dev.prisma.ac.gui.Lang.t("&7quanto si e' spostato.", "&7how far they moved."),
                    "", dev.prisma.ac.gui.Lang.t("&eClick: avvia", "&eClick: start")), click -> test("knockback"));
            // 0.12: the invisible bot (also /bot check)
            set(51, Items.of("ARMOR_STAND", dev.prisma.ac.gui.Lang.t("&bProva bot", "&bBot test"),
                    dev.prisma.ac.gui.Lang.t("&7Un bot invisibile gli sta sopra la nuca", "&7An invisible bot hovers above their head"),
                    dev.prisma.ac.gui.Lang.t("&7per qualche secondo: un umano non lo", "&7for a few seconds: a human can't"),
                    dev.prisma.ac.gui.Lang.t("&7vede, un killaura lo colpisce.", "&7see it, a killaura hits it."),
                    "", dev.prisma.ac.gui.Lang.t("&eClick: avvia", "&eClick: start")), click -> test("bot"));
        }

        if (online != null && viewer.hasPermission("prisma.freeze")) {
            boolean frozen = plugin.getStaff().getFreeze().isFrozen(online);
            set(44, Items.glow(Items.of(frozen ? "BLUE_ICE" : "ICE", frozen ? dev.prisma.ac.gui.Lang.t("&bLibera", "&bRelease") : "&bFreeze",
                    frozen ? dev.prisma.ac.gui.Lang.t("&7E' bloccato per un controllo.", "&7Frozen for a check.") : dev.prisma.ac.gui.Lang.t("&7Bloccalo sul posto per un controllo hack:", "&7Freeze them in place for a hack check:"),
                    frozen ? "" : dev.prisma.ac.gui.Lang.t("&7non si muove, non usa comandi, puo' solo scrivere.", "&7they can't move or use commands, only chat."),
                    "",
                    "&eClick: " + (frozen ? dev.prisma.ac.gui.Lang.t("liberalo", "release") : dev.prisma.ac.gui.Lang.t("bloccalo", "freeze"))), frozen), click -> {
                Player now = Bukkit.getPlayerExact(target);
                if (now == null) {
                    viewer.sendMessage(Text.color("&c" + target + dev.prisma.ac.gui.Lang.t(" non e' online.", " is not online.")));
                    return;
                }
                if (!plugin.getStaff().getFreeze().isFrozen(now) && now.hasPermission("prisma.immune")) {
                    viewer.sendMessage(Text.color("&c" + now.getName() + dev.prisma.ac.gui.Lang.t(" e' protetto (prisma.immune).", " is protected (prisma.immune).")));
                    return;
                }
                plugin.getStaff().getFreeze().toggle(now, viewer.getName());
                redraw();
            });
        }
        // --- banwave (only if enabled, or if they are already queued) ---
        if (viewer.hasPermission("prisma.banwave") && (wave.isEnabled() || queued != null)) {
            if (queued != null) {
                set(36, Items.of("TNT_MINECART", dev.prisma.ac.gui.Lang.t("&6In coda per la banwave", "&6Queued for the banwave"),
                        "&7" + wave.describe(queued),
                        "&8" + queued.source(),
                        "",
                        dev.prisma.ac.gui.Lang.t("&cClick: togli dalla coda", "&cClick: remove from the queue")), click -> {
                    wave.remove(queued.uuid(), target);
                    viewer.sendMessage(Text.color(Text.PREFIX + "&a" + target + dev.prisma.ac.gui.Lang.t(" tolto dalla coda della banwave.", " removed from the banwave queue.")));
                    redraw();
                });
            } else if (viewer.hasPermission("prisma.punish")) {
                set(36, Items.of("TNT", dev.prisma.ac.gui.Lang.t("&6Metti nella banwave", "&6Add to the banwave"),
                        dev.prisma.ac.gui.Lang.t("&7Non lo banna adesso: parte con la", "&7Doesn't ban them now: goes out with the"),
                        dev.prisma.ac.gui.Lang.t("&7prossima ondata (", "&7next wave (") + wave.nextRunText() + "),",
                        dev.prisma.ac.gui.Lang.t("&7insieme agli altri.", "&7together with the others."),
                        "",
                        dev.prisma.ac.gui.Lang.t("&eClick: scegli il motivo", "&eClick: pick the reason")), click -> new ReasonPickerMenu(plugin, viewer, this, reason -> {
                    if (reason.getType() != PunishReason.Type.BAN) {
                        viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cNella banwave vanno solo i ban: scegli un motivo di tipo ban.", "&cOnly bans go in the banwave: pick a ban-type reason.")));
                        return;
                    }
                    String error = wave.addManual(target, reason, "", 0L, by);
                    if (error != null) {
                        viewer.sendMessage(Text.color(Text.PREFIX + "&c" + error));
                    }
                    open();
                }).open());
            }
        }

        back(45, parent);
        fillRow(0);
        fillRow(4);
        fillRow(5);
    }

    private void confirm(String question, List<String> details, Runnable action) {
        new ConfirmMenu(plugin, viewer, this, question, details, action).open();
    }

    private void done(String error) {
        if (error != null) {
            viewer.sendMessage(Text.color(Text.PREFIX + "&c" + error));
        }
    }

    private void test(String type) {
        Player online = Bukkit.getPlayerExact(target);
        if (online == null) {
            viewer.sendMessage(Text.color("&c" + target + dev.prisma.ac.gui.Lang.t(" non e' online.", " is not online.")));
            return;
        }
        viewer.closeInventory();
        String error = plugin.getStaff().getTests().start(type, online, viewer.getUniqueId(), false);
        if (error != null) {
            viewer.sendMessage(Text.color(Text.PREFIX + "&c" + error));
        }
    }

    /** Sus list, VL, ping and the checks that flagged: the card at the top of the menu. */
    static List<String> playerInfo(PrismaPlugin plugin, PlayerData data) {
        List<String> lore = new ArrayList<>();
        if (plugin.getSuspicion() != null) {
            double score = plugin.getSuspicion().scoreOf(data.getUuid());
            lore.add(dev.prisma.ac.gui.Lang.t("&7Sospetto (sus list): ", "&7Suspicion (sus list): ") + plugin.getSuspicion().color(score)
                    + dev.prisma.ac.sus.SuspicionService.round(score) + " &8(" + plugin.getSuspicion().level(score) + ")");
        }
        lore.add(dev.prisma.ac.gui.Lang.t("&7VL totale: &f", "&7Total VL: &f") + dev.prisma.ac.math.MathUtil.round(data.getTotalVl(), 1));
        lore.add("&7Ping: &f" + data.getTransactionPing() + " ms");
        List<dev.prisma.ac.check.Check> flagged = new ArrayList<>();
        for (dev.prisma.ac.check.Check check : data.getChecks()) {
            if (check.getViolations() > 0) {
                flagged.add(check);
            }
        }
        flagged.sort(java.util.Comparator.comparingDouble(dev.prisma.ac.check.Check::getViolations).reversed());
        if (!flagged.isEmpty()) {
            lore.add("");
            lore.add(dev.prisma.ac.gui.Lang.t("&7Check segnalati:", "&7Flagged checks:"));
            for (int i = 0; i < Math.min(6, flagged.size()); i++) {
                dev.prisma.ac.check.Check check = flagged.get(i);
                lore.add("&8- &c" + check.getName() + " &7x" + (int) check.getViolations());
            }
        }
        return lore;
    }
}
