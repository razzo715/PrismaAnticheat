package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.staff.ConfigEditor;
import dev.prisma.ac.staff.Text;
import org.bukkit.entity.Player;

import java.util.List;

/** Active tests: autototem and knockback, on command or automatic. */
public final class TestsMenu extends Menu {

    private final Menu parent;

    public TestsMenu(PrismaPlugin plugin, Player viewer, Menu parent) {
        super(plugin, viewer);
        this.parent = parent;
    }

    @Override
    protected String title() {
        return dev.prisma.ac.gui.Lang.t("&8Prove attive", "&8Active tests");
    }

    @Override
    protected int rows() {
        return 4;
    }

    @Override
    protected void build() {
        ConfigEditor editor = plugin.getStaff().getEditor();

        set(4, Items.of("TOTEM_OF_UNDYING", dev.prisma.ac.gui.Lang.t("&b&lProve attive", "&b&lActive tests"),
                dev.prisma.ac.gui.Lang.t("&7L'anticheat fa qualcosa al giocatore e", "&7The anticheat does something to the player and"),
                dev.prisma.ac.gui.Lang.t("&7guarda come reagisce il client.", "&7watches how the client reacts."),
                "",
                dev.prisma.ac.gui.Lang.t("&fA comando&7: /prisma test <giocatore> <prova>", "&fBy command&7: /prisma test <player> <test>"),
                dev.prisma.ac.gui.Lang.t("&7oppure dal menu /punish di quel giocatore.", "&7or from that player's /punish menu."),
                dev.prisma.ac.gui.Lang.t("&fAutomatica&7: parte da sola quando c'e' un", "&fAutomatic&7: starts by itself when there is a"),
                dev.prisma.ac.gui.Lang.t("&7sospetto. Il risultato arriva allo staff.", "&7suspicion. The result goes to the staff.")));

        boolean totemAuto = editor.getDouble("checks.autototem.challenge", 1) >= 0.5;
        set(10, Items.toggle(totemAuto, dev.prisma.ac.gui.Lang.t("Autototem automatico", "Automatic autototem"), List.of(
                dev.prisma.ac.gui.Lang.t("&7Il totem viene tolto dalla mano sinistra", "&7The totem is taken out of the off hand"),
                dev.prisma.ac.gui.Lang.t("&7e si misura quanto ci mette a tornare.", "&7and the time it takes to come back is measured."),
                dev.prisma.ac.gui.Lang.t("&7Acceso: il check lo fa da solo quando la", "&7On: the check does it by itself when the"),
                dev.prisma.ac.gui.Lang.t("&7reazione a un totem scoppiato e' sospetta.", "&7reaction to a popped totem is suspicious."),
                dev.prisma.ac.gui.Lang.t("&7Spento: solo con &f/prisma test <g> autototem&7.", "&7Off: only with &f/prisma test <player> autototem&7."))), click -> {
            editor.set("checks.autototem.challenge", totemAuto ? 0 : 1);
            editor.saveAndApply();
            redraw();
        });
        set(11, Items.of("COMPARATOR", dev.prisma.ac.gui.Lang.t("&bParametri autototem", "&bAutototem parameters"),
                dev.prisma.ac.gui.Lang.t("&7Tempi di reazione, finestra, pausa", "&7Reaction times, window, cooldown"),
                dev.prisma.ac.gui.Lang.t("&7fra due prove automatiche.", "&7between two automatic tests."),
                "",
                dev.prisma.ac.gui.Lang.t("&eClick: apri", "&eClick: open")), click -> new CheckMenu(plugin, viewer, this, "autototem").open());

        boolean kbAuto = editor.getBoolean("tests.knockback.auto", false);
        set(13, Items.toggle(kbAuto, dev.prisma.ac.gui.Lang.t("Knockback automatico", "Automatic knockback"), List.of(
                dev.prisma.ac.gui.Lang.t("&7Il server da' una spinta come un colpo e", "&7The server gives a push like a hit and"),
                dev.prisma.ac.gui.Lang.t("&7misura quanto si sposta il giocatore.", "&7measures how far the player moves."),
                dev.prisma.ac.gui.Lang.t("&7Acceso: parte da sola quando il check", "&7On: starts by itself when the"),
                dev.prisma.ac.gui.Lang.t("&7velocity segnala (una volta ogni pausa).", "&7velocity check flags (once per cooldown)."),
                dev.prisma.ac.gui.Lang.t("&7Spento: solo con &f/prisma test <g> knockback&7.", "&7Off: only with &f/prisma test <player> knockback&7."))), click -> {
            editor.set("tests.knockback.auto", !kbAuto);
            editor.saveAndApply();
            redraw();
        });

        double strength = editor.getDouble("tests.knockback.strength", 0.4);
        set(14, Items.of("SLIME_BALL", dev.prisma.ac.gui.Lang.t("&bForza della spinta", "&bPush strength"),
                "&7" + Text.number(strength) + dev.prisma.ac.gui.Lang.t(" &8(un colpo normale ~0.4)", " &8(a normal hit ~0.4)"),
                "",
                dev.prisma.ac.gui.Lang.t("&aSinistro: +0.05   &cDestro: -0.05", "&aLeft: +0.05   &cRight: -0.05")), click -> {
            double next = Math.max(0.2, Math.min(1.0, strength + (click.isRightClick() ? -0.05 : 0.05)));
            editor.set("tests.knockback.strength", Math.round(next * 100) / 100.0);
            editor.saveAndApply();
            redraw();
        });

        double cooldown = editor.getDouble("tests.knockback.cooldownSeconds", 300);
        set(15, Items.of("CLOCK", dev.prisma.ac.gui.Lang.t("&bPausa fra prove automatiche", "&bCooldown between automatic tests"),
                "&7" + Text.number(cooldown) + dev.prisma.ac.gui.Lang.t(" secondi per giocatore", " seconds per player"),
                "",
                dev.prisma.ac.gui.Lang.t("&aSinistro: +60   &cDestro: -60", "&aLeft: +60   &cRight: -60")), click -> {
            editor.set("tests.knockback.cooldownSeconds", Math.max(30, cooldown + (click.isRightClick() ? -60 : 60)));
            editor.saveAndApply();
            redraw();
        });

        // 0.12: the invisible bot for killaura (aurabot check)
        boolean botAuto = editor.getDouble("checks.aurabot.challenge", 1) >= 0.5;
        set(19, Items.toggle(botAuto, dev.prisma.ac.gui.Lang.t("Bot automatico", "Automatic bot"), List.of(
                dev.prisma.ac.gui.Lang.t("&7Un bot invisibile sta sopra la nuca del", "&7An invisible bot hovers above the"),
                dev.prisma.ac.gui.Lang.t("&7giocatore: un umano non lo vede, un", "&7player's head: a human can't see it, a"),
                dev.prisma.ac.gui.Lang.t("&7killaura lo colpisce.", "&7killaura hits it."),
                dev.prisma.ac.gui.Lang.t("&7Acceso: parte da solo quando un check di", "&7On: starts by itself when an aim or"),
                dev.prisma.ac.gui.Lang.t("&7mira o combattimento segnala uno che", "&7combat check flags someone who"),
                dev.prisma.ac.gui.Lang.t("&7sta combattendo (una volta ogni pausa).", "&7is fighting (once per cooldown)."),
                dev.prisma.ac.gui.Lang.t("&7Spento: solo con &f/bot check <g>&7.", "&7Off: only with &f/bot check <player>&7."))), click -> {
            editor.set("checks.aurabot.challenge", botAuto ? 0 : 1);
            editor.saveAndApply();
            redraw();
        });
        set(20, Items.of("ARMOR_STAND", dev.prisma.ac.gui.Lang.t("&bParametri bot", "&bBot parameters"),
                dev.prisma.ac.gui.Lang.t("&7Durata, distanza, altezza, invisibile,", "&7Duration, distance, height, invisible,"),
                dev.prisma.ac.gui.Lang.t("&7nome copiato, pausa fra due prove.", "&7copied name, cooldown between two tests."),
                "",
                dev.prisma.ac.gui.Lang.t("&eClick: apri", "&eClick: open")), click -> new CheckMenu(plugin, viewer, this, "aurabot").open());

        set(22, Items.of("BOOK", dev.prisma.ac.gui.Lang.t("&bCome leggere i risultati", "&bHow to read the results"),
                dev.prisma.ac.gui.Lang.t("&a&lNORMALE&7: reazione umana.", "&a&lNORMAL&7: human reaction."),
                dev.prisma.ac.gui.Lang.t("&6&lDUBBIO&7: ripeti la prova (tasti premuti,", "&6&lDOUBTFUL&7: repeat the test (keys pressed,"),
                dev.prisma.ac.gui.Lang.t("&7colpi durante la prova, lag).", "&7hits during the test, lag)."),
                dev.prisma.ac.gui.Lang.t("&c&lSOSPETTO&7: reazione impossibile per un", "&c&lSUSPICIOUS&7: impossible reaction for a"),
                dev.prisma.ac.gui.Lang.t("&7client vanilla. Non punisce da solo:", "&7vanilla client. It does not punish by itself:"),
                dev.prisma.ac.gui.Lang.t("&7decidi tu, magari dopo una seconda prova.", "&7you decide, maybe after a second test.")));
        back(27, parent);
        fillEmpty();
    }
}
