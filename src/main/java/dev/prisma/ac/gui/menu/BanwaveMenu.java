package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.staff.Banwave;
import dev.prisma.ac.staff.BanwaveQueue;
import dev.prisma.ac.staff.ConfigEditor;
import dev.prisma.ac.staff.PunishReason;
import dev.prisma.ac.staff.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;

/**
 * The banwave in a menu: on/off, how often, announcement, who is in the
 * queue (left = ban menu, right = remove), launch now, clear.
 */
public final class BanwaveMenu extends Menu {

    /** Minutes between one wave and the next; 0 = on command only. */
    private static final int[] EVERY = {0, 15, 30, 60, 120, 360, 720, 1440};

    private final Menu parent;

    public BanwaveMenu(PrismaPlugin plugin, Player viewer, Menu parent) {
        super(plugin, viewer);
        this.parent = parent;
    }

    @Override
    protected String title() {
        return "&8Banwave";
    }

    @Override
    protected int rows() {
        return 5;
    }

    static String everyLabel(int minutes) {
        if (minutes <= 0) {
            return dev.prisma.ac.gui.Lang.t("solo a comando", "on command only");
        }
        return dev.prisma.ac.gui.Lang.t("ogni ", "every ") + Text.formatDuration(minutes * 60_000L);
    }

    @Override
    protected void build() {
        ConfigEditor editor = plugin.getStaff().getEditor();
        Banwave wave = plugin.getStaff().getBanwave();
        boolean on = editor.getBoolean("banwave.enabled", false);
        int every = (int) editor.getDouble("banwave.everyMinutes", 60);
        List<BanwaveQueue.Entry> entries = wave.entries();
        boolean canRun = viewer.hasPermission("prisma.banwave");

        List<String> info = new ArrayList<>();
        info.add(dev.prisma.ac.gui.Lang.t("&7Stato: ", "&7Status: ") + (on ? dev.prisma.ac.gui.Lang.t("&aaccesa", "&aon") : dev.prisma.ac.gui.Lang.t("&cspenta", "&coff")));
        info.add(dev.prisma.ac.gui.Lang.t("&7In coda: &f", "&7Queued: &f") + entries.size());
        info.add(dev.prisma.ac.gui.Lang.t("&7Prossima ondata: &f", "&7Next wave: &f") + (on ? wave.nextRunText() : "-"));
        info.add("");
        info.add(dev.prisma.ac.gui.Lang.t("&7Accesa: i ban AUTOMATICI non partono", "&7On: AUTOMATIC bans are not issued"));
        info.add(dev.prisma.ac.gui.Lang.t("&7subito, vanno in coda e partono tutti", "&7right away, they are queued and all go out"));
        info.add(dev.prisma.ac.gui.Lang.t("&7insieme. Chi bara non capisce cosa", "&7together. Cheaters cannot tell what"));
        info.add(dev.prisma.ac.gui.Lang.t("&7l'ha fatto beccare.", "&7got them caught."));
        info.add(dev.prisma.ac.gui.Lang.t("&7Espulsioni, avvisi e i ban dati a mano", "&7Kicks, warnings and manual bans"));
        info.add(dev.prisma.ac.gui.Lang.t("&7restano immediati.", "&7stay immediate."));
        if (!on && !entries.isEmpty()) {
            info.add("");
            info.add(dev.prisma.ac.gui.Lang.t("&cSpenta ma con ", "&cOff but with ") + entries.size() + dev.prisma.ac.gui.Lang.t(" in coda:", " queued:"));
            info.add(dev.prisma.ac.gui.Lang.t("&clanciala o svuotala qui sotto.", "&crun it or clear it below."));
        }
        set(4, Items.of("TNT", "&c&lBanwave", info));

        set(10, Items.toggle(on, "Banwave", List.of(
                dev.prisma.ac.gui.Lang.t("&7Spenta (di fabbrica): i ban automatici", "&7Off (factory default): automatic bans"),
                dev.prisma.ac.gui.Lang.t("&7partono subito, come sempre.", "&7start right away, as always."))), click -> {
            editor.set("banwave.enabled", !on);
            editor.saveAndApply();
            redraw();
        });

        int index = 0;
        for (int i = 0; i < EVERY.length; i++) {
            if (Math.abs(EVERY[i] - every) < Math.abs(EVERY[index] - every)) {
                index = i;
            }
        }
        List<String> everyLore = new ArrayList<>();
        everyLore.add(dev.prisma.ac.gui.Lang.t("&7Quando parte l'ondata:", "&7When the wave runs:"));
        for (int i = 0; i < EVERY.length; i++) {
            everyLore.add((i == index ? "&a> " : "&8  ") + everyLabel(EVERY[i]));
        }
        everyLore.add("");
        everyLore.add(dev.prisma.ac.gui.Lang.t("&aSinistro: avanti   &cDestro: indietro", "&aLeft: next   &cRight: back"));
        int chosen = index;
        set(11, Items.of("CLOCK", dev.prisma.ac.gui.Lang.t("&bOgni quanto", "&bHow often"), everyLore), click -> {
            int next = (chosen + (click.isRightClick() ? EVERY.length - 1 : 1)) % EVERY.length;
            editor.set("banwave.everyMinutes", EVERY[next]);
            editor.saveAndApply();
            redraw();
        });

        boolean announce = editor.getBoolean("banwave.announce", true);
        String message = editor.getString("banwave.message", "");
        set(12, Items.toggle(announce, dev.prisma.ac.gui.Lang.t("Annuncio a tutti", "Announce to everyone"), List.of(
                dev.prisma.ac.gui.Lang.t("&7Dopo l'ondata, a tutto il server:", "&7After the wave, to the whole server:"),
                message.isBlank() ? dev.prisma.ac.gui.Lang.t("&8(nessun messaggio)", "&8(no message)") : message.replace("%count%", "3").replace("%players%", "..."),
                "",
                dev.prisma.ac.gui.Lang.t("&eShift+click: cambia il messaggio", "&eShift+click: change the message"),
                dev.prisma.ac.gui.Lang.t("&8(%count% = quanti, %players% = i nomi)", "&8(%count% = how many, %players% = the names)"))), click -> {
            if (click.isShiftClick()) {
                chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Messaggio dell'ondata (%count% = quanti, %players% = i nomi, & per i colori)", "Wave message (%count% = how many, %players% = the names, & for colours)"),
                        text -> {
                            editor.set("banwave.message", text);
                            editor.saveAndApply();
                            open();
                        }, this::open);
                return;
            }
            editor.set("banwave.announce", !announce);
            editor.saveAndApply();
            redraw();
        });

        if (canRun) {
            set(14, Items.glow(Items.of("TNT", dev.prisma.ac.gui.Lang.t("&c&lLancia adesso", "&c&lRun now"),
                    entries.isEmpty() ? dev.prisma.ac.gui.Lang.t("&7La coda e' vuota.", "&7The queue is empty.") : dev.prisma.ac.gui.Lang.t("&7Banna adesso i &f", "&7Bans the &f") + entries.size() + dev.prisma.ac.gui.Lang.t(" &7in coda.", " &7queued players now."),
                    "",
                    dev.prisma.ac.gui.Lang.t("&eClick: lancia (chiede conferma)", "&eClick: run (asks for confirmation)")), !entries.isEmpty()), click -> {
                if (wave.size() == 0) {
                    viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&7La coda e' vuota.", "&7The queue is empty.")));
                    return;
                }
                new ConfirmMenu(plugin, viewer, this, dev.prisma.ac.gui.Lang.t("Bannare adesso ", "Ban ") + wave.size() + dev.prisma.ac.gui.Lang.t(" giocatori?", " players now?"),
                        List.of(dev.prisma.ac.gui.Lang.t("&7Tutti quelli in coda, ognuno col suo motivo.", "&7Everyone in the queue, each with their own reason.")),
                        () -> wave.run(dev.prisma.ac.gui.Lang.t("lanciata da ", "launched by ") + viewer.getName())).open();
            });
            set(15, Items.of("BUCKET", dev.prisma.ac.gui.Lang.t("&6Svuota la coda", "&6Clear the queue"),
                    dev.prisma.ac.gui.Lang.t("&7Toglie tutti dalla coda: nessuno", "&7Removes everyone from the queue: nobody"),
                    dev.prisma.ac.gui.Lang.t("&7viene bannato.", "&7gets banned."),
                    "",
                    dev.prisma.ac.gui.Lang.t("&eClick: svuota (chiede conferma)", "&eClick: clear (asks for confirmation)")), click -> {
                if (wave.size() == 0) {
                    viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&7La coda e' gia' vuota.", "&7The queue is already empty.")));
                    return;
                }
                new ConfirmMenu(plugin, viewer, this, dev.prisma.ac.gui.Lang.t("Svuotare la coda?", "Clear the queue?"),
                        List.of("&7" + wave.size() + dev.prisma.ac.gui.Lang.t(" giocatori tolti, nessun ban.", " players removed, no bans.")),
                        () -> {
                            int n = wave.clear();
                            viewer.sendMessage(Text.color(Text.PREFIX + dev.prisma.ac.gui.Lang.t("&aCoda svuotata (", "&aQueue cleared (") + n + dev.prisma.ac.gui.Lang.t(" tolti).", " removed).")));
                            open();
                        }).open();
            });
            set(16, Items.of("NAME_TAG", dev.prisma.ac.gui.Lang.t("&bMetti in coda un giocatore", "&bQueue a player"),
                    on ? dev.prisma.ac.gui.Lang.t("&7Scrivi il nome, poi scegli il motivo.", "&7Type the name, then pick the reason.") : dev.prisma.ac.gui.Lang.t("&8Prima accendi la banwave.", "&8Turn on the banwave first."),
                    "",
                    dev.prisma.ac.gui.Lang.t("&eClick: scrivi il nome", "&eClick: type the name")), click -> {
                if (!wave.isEnabled()) {
                    viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cPrima accendi la banwave.", "&cTurn on the banwave first.")));
                    return;
                }
                if (!viewer.hasPermission("prisma.punish")) {
                    viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cServe prisma.punish per scegliere un motivo.", "&cYou need prisma.punish to pick a reason.")));
                    return;
                }
                chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Nome del giocatore da mettere in coda", "Name of the player to queue"), name ->
                        pickReason(name.trim()), this::open);
            });
        }

        // who is in the queue
        int slot = 18;
        for (BanwaveQueue.Entry entry : entries) {
            if (slot > 35) {
                break;
            }
            if (slot == 35 && entries.size() > 18) {
                set(35, Items.of("PAPER", "&7+" + (entries.size() - 17) + dev.prisma.ac.gui.Lang.t(" altri", " more"),
                        dev.prisma.ac.gui.Lang.t("&7Tutta la coda: &f/banwave list", "&7Full queue: &f/banwave list")));
                break;
            }
            Player online = Bukkit.getPlayer(entry.uuid());
            List<String> lore = new ArrayList<>();
            lore.add("&7" + wave.describe(entry));
            if (!entry.source().isEmpty()) {
                lore.add("&8" + entry.source());
            }
            lore.add(dev.prisma.ac.gui.Lang.t("&8In coda dal ", "&8Queued since ") + Text.formatDate(entry.added()));
            lore.add(online != null ? "&aOnline" : "&8Offline");
            lore.add("");
            lore.add(dev.prisma.ac.gui.Lang.t("&eSinistro: menu ban", "&eLeft: ban menu"));
            if (canRun) {
                lore.add(dev.prisma.ac.gui.Lang.t("&cDestro: togli dalla coda", "&cRight: remove from queue"));
            }
            String name = entry.name();
            set(slot++, Items.head(online, "&f" + name, lore), click -> {
                if (click.isRightClick()) {
                    if (!canRun) {
                        return;
                    }
                    BanwaveQueue.Entry removed = wave.remove(entry.uuid(), name);
                    viewer.sendMessage(Text.color(Text.PREFIX + (removed != null
                            ? "&a" + name + dev.prisma.ac.gui.Lang.t(" tolto dalla coda.", " removed from the queue.") : "&7" + name + dev.prisma.ac.gui.Lang.t(" non era piu' in coda.", " was no longer queued."))));
                    redraw();
                    return;
                }
                if (viewer.hasPermission("prisma.punish")) {
                    new PunishMenu(plugin, viewer, this, name).open();
                }
            });
        }
        if (entries.isEmpty()) {
            set(22, Items.of("LIME_STAINED_GLASS_PANE", dev.prisma.ac.gui.Lang.t("&7Nessuno in coda", "&7Nobody queued")));
        }

        back(36, parent);
        fillRow(0);
        fillRow(1);
        fillRow(4);
    }

    /** After the name: the reason (only ban-type ones). */
    private void pickReason(String name) {
        if (name.isEmpty()) {
            open();
            return;
        }
        new ReasonPickerMenu(plugin, viewer, this, reason -> {
            if (reason.getType() != PunishReason.Type.BAN) {
                viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cNella banwave vanno solo i ban: scegli un motivo di tipo ban.", "&cOnly bans go into the banwave: pick a ban-type reason.")));
                return;
            }
            String error = plugin.getStaff().getBanwave().addManual(name, reason, "", 0L, viewer.getName());
            if (error != null) {
                viewer.sendMessage(Text.color(Text.PREFIX + "&c" + error));
            }
            open();
        }).open();
    }
}
