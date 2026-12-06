package dev.prisma.ac.staff.test;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.data.PlayerData;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.util.UUID;

/**
 * Autototem test launched by staff.
 *
 * It is the same test the autototem check performs on its own (section C), but
 * on request: the totem is removed from the off hand and put in the main
 * inventory (not in the hotbar: to put it back by hand the inventory has to be
 * opened). It measures how long it takes to come back from when the client
 * SAW the empty hand (marked PING behind the inventory change).
 * A person, even a fast one, is well above 300 ms; an autototem responds
 * within a tick or two.
 *
 * Safeguards: if a lethal hit arrives during the test, the totem goes back to
 * the hand before the damage (it pops normally); if the player does not put it
 * back, after the window the totem goes back to the hand by itself; never in
 * creative/spectator. If the player is not holding a totem at launch, the
 * test waits up to 60 seconds for them to equip one.
 */
final class TotemTest extends ActiveTest {

    private static final long WAIT_MS = 60_000L;

    private final PlayerData data;
    private boolean moved;
    private boolean announcedWait;
    private int slot = -1;
    private int marker;
    private long movedAt;

    TotemTest(PrismaPlugin plugin, Player target, PlayerData data, UUID staff, boolean automatic) {
        super(plugin, target, staff, automatic);
        this.data = data;
    }

    @Override
    String name() {
        return "autototem";
    }

    @Override
    boolean tick(long now) {
        if (!moved) {
            return tryStart(now);
        }
        PlayerInventory inventory = target.getInventory();
        if (isTotem(inventory.getItemInOffHand())) {
            long reaction = reaction(now);
            long limit = (long) plugin.getSettings().getCheckValue("autototem", "challengeReactionMs", 300.0);
            String who = "&f" + target.getName();
            if (reaction < 0L) {
                report(dev.prisma.ac.gui.Lang.t("&7Prova autototem su ", "&7Autototem test on ") + who + dev.prisma.ac.gui.Lang.t("&7: totem rimesso, ma il PING di controllo si e' perso.", "&7: totem put back, but the control PING was lost.")
                        + dev.prisma.ac.gui.Lang.t(" &8Risultato non valido, ripeti.", " &8Invalid result, run it again."));
            } else if (reaction <= limit) {
                report(dev.prisma.ac.gui.Lang.t("&c&lSOSPETTO &7Prova autototem su ", "&c&lSUSPICIOUS &7Autototem test on ") + who + dev.prisma.ac.gui.Lang.t("&7: totem rimesso in &c", "&7: totem put back in &c") + reaction
                        + dev.prisma.ac.gui.Lang.t(" ms &7da quando ha visto la mano vuota &8(limite umano ", " ms &7after seeing the empty hand &8(human limit ") + limit + " ms)");
            } else {
                report(dev.prisma.ac.gui.Lang.t("&a&lNORMALE &7Prova autototem su ", "&a&lNORMAL &7Autototem test on ") + who + dev.prisma.ac.gui.Lang.t("&7: totem rimesso in &a", "&7: totem put back in &a") + reaction + " ms");
            }
            return true;
        }
        long window = (long) plugin.getSettings().getCheckValue("autototem", "challengeWindowMs", 3000.0);
        if (now - movedAt > window) {
            restore();
            report(dev.prisma.ac.gui.Lang.t("&a&lNORMALE &7Prova autototem su &f", "&a&lNORMAL &7Autototem test on &f") + target.getName() + dev.prisma.ac.gui.Lang.t("&7: non ha rimesso il totem in ", "&7: did not put the totem back within ")
                    + (window / 1000.0) + dev.prisma.ac.gui.Lang.t(" s. &8Il totem e' tornato in mano da solo.", " s. &8The totem was given back automatically."));
            return true;
        }
        return false;
    }

    private boolean tryStart(long now) {
        GameMode mode = target.getGameMode();
        if (mode == GameMode.CREATIVE || mode == GameMode.SPECTATOR) {
            report(dev.prisma.ac.gui.Lang.t("&7Prova autototem su &f", "&7Autototem test on &f") + target.getName() + dev.prisma.ac.gui.Lang.t(" &7annullata: e' in ", " &7cancelled: they are in ") + mode.name().toLowerCase() + ".");
            return true;
        }
        if (now - startedAt > WAIT_MS) {
            report(dev.prisma.ac.gui.Lang.t("&7Prova autototem su &f", "&7Autototem test on &f") + target.getName()
                    + dev.prisma.ac.gui.Lang.t(" &7annullata: in 60 s non ha mai avuto un totem nella mano sinistra.", " &7cancelled: in 60 s they never had a totem in their offhand."));
            return true;
        }
        PlayerInventory inventory = target.getInventory();
        ItemStack totem = inventory.getItemInOffHand();
        if (!isTotem(totem) || data.getAutoTotemCheck().isChallengeActive()) {
            if (!announcedWait) {
                announcedWait = true;
                report(dev.prisma.ac.gui.Lang.t("&7Prova autototem su &f", "&7Autototem test on &f") + target.getName()
                        + dev.prisma.ac.gui.Lang.t("&7: non ha un totem nella mano sinistra. Parte appena ne mette uno (max 60 s).", "&7: no totem in their offhand. It starts as soon as they put one there (max 60 s)."));
            }
            return false;
        }
        int free = -1;
        for (int i = 9; i <= 35; i++) {
            ItemStack item = inventory.getItem(i);
            if (item == null || item.getType().name().endsWith("AIR")) {
                free = i;
                break;
            }
        }
        if (free < 0) {
            report(dev.prisma.ac.gui.Lang.t("&7Prova autototem su &f", "&7Autototem test on &f") + target.getName()
                    + dev.prisma.ac.gui.Lang.t(" &7annullata: inventario pieno, non c'e' dove spostare il totem.", " &7cancelled: inventory full, nowhere to move the totem."));
            return true;
        }
        inventory.setItem(free, totem.clone());
        inventory.setItemInOffHand(null);
        target.updateInventory();
        marker = data.getTransactions().sendMarker();
        slot = free;
        movedAt = now;
        moved = true;
        if (staff != null) {
            plugin.getStaff().getAlerts().report(staff, false,
                    dev.prisma.ac.gui.Lang.t("&7Prova autototem su &f", "&7Autototem test on &f") + target.getName() + dev.prisma.ac.gui.Lang.t("&7: totem spostato, aspetto la reazione...", "&7: totem moved, waiting for the reaction..."));
        }
        return false;
    }

    /** As in the check: from the PONG of the marked PING; no PONG within one ping = acted before seeing. */
    private long reaction(long now) {
        long seen = marker == 0 ? 0L : data.getTransactions().markerAckTime(marker);
        if (seen > 0L) {
            return Math.max(0L, now - seen);
        }
        long ping = Math.max(0, target.getPing());
        return now - movedAt <= ping + 100L ? 0L : -1L;
    }

    /** The totem goes back to the hand if the hand is still empty. */
    private void restore() {
        if (!moved || slot < 0) {
            return;
        }
        PlayerInventory inventory = target.getInventory();
        ItemStack offhand = inventory.getItemInOffHand();
        ItemStack stashed = inventory.getItem(slot);
        boolean empty = offhand == null || offhand.getType().name().endsWith("AIR");
        if (empty && isTotem(stashed)) {
            inventory.setItemInOffHand(stashed.clone());
            inventory.setItem(slot, null);
            target.updateInventory();
        }
        slot = -1;
    }

    /**
     * A lethal hit is about to land and the totem is still where the test
     * put it: it is put back in the hand IMMEDIATELY, before the damage applies.
     * This way it is Minecraft that pops the totem, with the right effects
     * (regeneration, absorption, fire resistance) and consuming the right
     * item. If in the meantime the player put something else in the off hand
     * (a shield), the two are swapped: nothing is lost.
     *
     * We do not "resurrect" by cancelling the EntityResurrectEvent: on Spigot
     * that route does not give the effects and may consume the wrong item.
     *
     * @return true if the totem went back to the hand.
     */
    @Override
    boolean onLethalDamage() {
        if (!moved || slot < 0) {
            return false;
        }
        PlayerInventory inventory = target.getInventory();
        ItemStack stashed = inventory.getItem(slot);
        if (!isTotem(stashed)) {
            slot = -1; // the player moved it elsewhere: it is no longer the test's business
            return false;
        }
        ItemStack offhand = inventory.getItemInOffHand();
        inventory.setItemInOffHand(stashed.clone());
        boolean empty = offhand == null || offhand.getType().name().endsWith("AIR");
        inventory.setItem(slot, empty ? null : offhand);
        target.updateInventory();
        slot = -1;
        return true;
    }

    @Override
    void abort(String why) {
        restore();
    }

    static boolean isTotem(ItemStack item) {
        return item != null && item.getType().name().equals("TOTEM_OF_UNDYING");
    }
}
