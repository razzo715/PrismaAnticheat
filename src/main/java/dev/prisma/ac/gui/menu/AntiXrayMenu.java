package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.staff.ConfigEditor;
import dev.prisma.ac.staff.Text;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The anti-xray in a few choices. The details (block lists, heights) stay
 * in "Avanzate" (Advanced) for those who want them.
 */
public final class AntiXrayMenu extends Menu {

    private static final String P = "antiEsp.blocks.";
    /** Amount of fake ores: label, density. */
    private static final Object[][] AMOUNTS = {{"Pochi", 0.03}, {"Normali", 0.06}, {"Tanti", 0.10}};
    private static final int[] DEPTHS = {16, 24, 32, 48};

    private final Menu parent;

    public AntiXrayMenu(PrismaPlugin plugin, Player viewer, Menu parent) {
        super(plugin, viewer);
        this.parent = parent;
    }

    @Override
    protected String title() {
        return "&8Anti-xray";
    }

    @Override
    protected int rows() {
        return 4;
    }

    @Override
    protected void build() {
        ConfigEditor editor = plugin.getStaff().getEditor();
        boolean on = editor.getBoolean(P + "enabled", true);

        set(4, Items.of("DIAMOND_ORE", "&b&lAnti-xray",
                dev.prisma.ac.gui.Lang.t("&7Chi usa l'xray vede solo roccia e", "&7Anyone using xray sees only stone and"),
                dev.prisma.ac.gui.Lang.t("&7minerali finti. Chi gioca normale non", "&7fake ores. Players playing normally"),
                dev.prisma.ac.gui.Lang.t("&7nota niente: i blocchi veri arrivano", "&7notice nothing: the real blocks arrive"),
                dev.prisma.ac.gui.Lang.t("&7appena diventano visibili.", "&7as soon as they become visible."),
                "",
                dev.prisma.ac.gui.Lang.t("&7Stato: ", "&7Status: ") + (on ? dev.prisma.ac.gui.Lang.t("&aacceso", "&aon") : dev.prisma.ac.gui.Lang.t("&cspento", "&coff"))));

        set(10, Items.toggle(on, "Anti-xray", List.of(dev.prisma.ac.gui.Lang.t("&7Tutto l'anti-xray dei blocchi.", "&7The whole block anti-xray."))), click -> {
            editor.set(P + "enabled", !on);
            editor.saveAndApply();
            redraw();
        });

        double density = editor.getDouble(P + "fake.density", 0.06);
        int current = 0;
        for (int i = 0; i < AMOUNTS.length; i++) {
            if (Math.abs(density - (double) AMOUNTS[i][1]) < Math.abs(density - (double) AMOUNTS[current][1])) {
                current = i;
            }
        }
        List<String> amountLore = new ArrayList<>();
        amountLore.add(dev.prisma.ac.gui.Lang.t("&7Quanti minerali finti nella roccia:", "&7How many fake ores in the stone:"));
        for (int i = 0; i < AMOUNTS.length; i++) {
            amountLore.add((i == current ? "&a> " : "&8  ") + AMOUNTS[i][0] + " &8("
                    + Math.round((double) AMOUNTS[i][1] * 100) + "%)");
        }
        amountLore.add("");
        amountLore.add(dev.prisma.ac.gui.Lang.t("&8Piu' finti = l'xray e' piu' inutile, ma i", "&8More fakes = xray is more useless, but"));
        amountLore.add(dev.prisma.ac.gui.Lang.t("&8chunk pesano un po' di piu'.", "&8chunks weigh a bit more."));
        amountLore.add(dev.prisma.ac.gui.Lang.t("&eClick: cambia", "&eClick: change"));
        int chosen = current;
        set(11, Items.of("GOLD_ORE", dev.prisma.ac.gui.Lang.t("&bMinerali finti", "&bFake ores"), amountLore), click -> {
            int next = (chosen + (click.isRightClick() ? AMOUNTS.length - 1 : 1)) % AMOUNTS.length;
            editor.set(P + "fake.density", AMOUNTS[next][1]);
            editor.saveAndApply();
            redraw();
        });

        boolean depth = editor.getBoolean(P + "depth.enabled", true);
        set(12, Items.toggle(depth, dev.prisma.ac.gui.Lang.t("Sotto il deepslate non si vede", "Hide what is below the deepslate"), List.of(
                dev.prisma.ac.gui.Lang.t("&7Sopra il deepslate: non arriva niente", "&7Above the deepslate: you receive nothing"),
                dev.prisma.ac.gui.Lang.t("&7di quello che c'e' sotto il deepslate.", "&7of what is below the deepslate."),
                dev.prisma.ac.gui.Lang.t("&7Nel deepslate: non arriva niente oltre", "&7In the deepslate: you receive nothing beyond"),
                dev.prisma.ac.gui.Lang.t("&7qualche blocco sotto di te.", "&7a few blocks below you."),
                dev.prisma.ac.gui.Lang.t("&7Al posto dei blocchi: roccia piena, mai", "&7In place of the blocks: solid stone, never"),
                dev.prisma.ac.gui.Lang.t("&7il vuoto. Senza xray non si nota.", "&7empty space. Without xray it goes unnoticed."))), click -> {
            editor.set(P + "depth.enabled", !depth);
            editor.saveAndApply();
            redraw();
        });

        int below = (int) editor.getDouble(P + "depth.below", 24);
        int belowIndex = 1;
        for (int i = 0; i < DEPTHS.length; i++) {
            if (Math.abs(DEPTHS[i] - below) < Math.abs(DEPTHS[belowIndex] - below)) {
                belowIndex = i;
            }
        }
        List<String> belowLore = new ArrayList<>();
        belowLore.add(dev.prisma.ac.gui.Lang.t("&7Nel deepslate si vede fino a:", "&7In the deepslate you can see down to:"));
        for (int i = 0; i < DEPTHS.length; i++) {
            belowLore.add((i == belowIndex ? "&a> " : "&8  ") + DEPTHS[i] + dev.prisma.ac.gui.Lang.t(" blocchi sotto di te", " blocks below you"));
        }
        belowLore.add("");
        belowLore.add(dev.prisma.ac.gui.Lang.t("&8Meno = piu' sicuro; piu' = meno chunk da", "&8Less = safer; more = fewer chunks to"));
        belowLore.add(dev.prisma.ac.gui.Lang.t("&8rimandare quando scendi.", "&8resend when you go down."));
        belowLore.add(dev.prisma.ac.gui.Lang.t("&eClick: cambia", "&eClick: change"));
        int bi = belowIndex;
        set(13, Items.of("DEEPSLATE", dev.prisma.ac.gui.Lang.t("&bQuanto si vede sotto", "&bHow far down you can see"), belowLore), click -> {
            int next = (bi + (click.isRightClick() ? DEPTHS.length - 1 : 1)) % DEPTHS.length;
            editor.set(P + "depth.below", DEPTHS[next]);
            editor.saveAndApply();
            redraw();
        });

        boolean containers = editor.getBoolean(P + "hideContainers", true);
        set(14, Items.toggle(containers, dev.prisma.ac.gui.Lang.t("Nascondi casse e contenitori", "Hide chests and containers"), List.of(
                dev.prisma.ac.gui.Lang.t("&7Casse, barili, shulker, forni... chiusi", "&7Chests, barrels, shulkers, furnaces... enclosed"),
                dev.prisma.ac.gui.Lang.t("&7nella roccia non si vedono con l'xray.", "&7in stone can't be seen with xray."))), click -> {
            editor.set(P + "hideContainers", !containers);
            editor.saveAndApply();
            redraw();
        });

        boolean rare = editor.getBoolean(P + "hideRare", true);
        set(15, Items.toggle(rare, dev.prisma.ac.gui.Lang.t("Nascondi spawner e blocchi rari", "Hide spawners and rare blocks"), List.of(
                dev.prisma.ac.gui.Lang.t("&7Spawner, trial spawner, vault, portali", "&7Spawners, trial spawners, vaults, End"),
                dev.prisma.ac.gui.Lang.t("&7dell'End, sabbia sospetta...", "&7portals, suspicious sand..."))), click -> {
            editor.set(P + "hideRare", !rare);
            editor.saveAndApply();
            redraw();
        });

        List<String> disabled = editor.getStringList(P + "disabledWorlds");
        List<String> worldLore = new ArrayList<>();
        worldLore.add(disabled.isEmpty() ? dev.prisma.ac.gui.Lang.t("&7Attivo in tutti i mondi.", "&7Active in all worlds.") : dev.prisma.ac.gui.Lang.t("&7Spento in: &f", "&7Off in: &f") + String.join(", ", disabled));
        worldLore.add("");
        worldLore.add(dev.prisma.ac.gui.Lang.t("&aSinistro: escludi un mondo   &cDestro: rimetti", "&aLeft: exclude a world   &cRight: put back"));
        set(16, Items.of("GRASS_BLOCK", dev.prisma.ac.gui.Lang.t("&bMondi esclusi", "&bExcluded worlds"), worldLore), click -> {
            boolean remove = click.isRightClick();
            chat().ask(viewer, remove ? dev.prisma.ac.gui.Lang.t("Mondo da rimettere (nome della cartella)", "World to put back (folder name)") : dev.prisma.ac.gui.Lang.t("Mondo da escludere (es. world_nether)", "World to exclude (e.g. world_nether)"),
                    text -> {
                        List<String> list = new ArrayList<>(editor.getStringList(P + "disabledWorlds"));
                        String world = text.trim();
                        boolean changed = remove ? list.removeIf(w -> w.equalsIgnoreCase(world))
                                : !list.contains(world) && list.add(world);
                        if (changed) {
                            editor.set(P + "disabledWorlds", list);
                            editor.saveAndApply();
                        }
                        viewer.sendMessage(Text.color(changed ? dev.prisma.ac.gui.Lang.t("&aFatto.", "&aDone.") : dev.prisma.ac.gui.Lang.t("&7Niente da cambiare.", "&7Nothing to change.")));
                        open();
                    }, this::open);
        });

        set(22, Items.of("COMPARATOR", dev.prisma.ac.gui.Lang.t("&7Avanzate", "&7Advanced"),
                dev.prisma.ac.gui.Lang.t("&7Le liste dei blocchi nascosti, la quota", "&7The lists of hidden blocks, the share"),
                dev.prisma.ac.gui.Lang.t("&7dei minerali finti, il livello del deepslate.", "&7of fake ores, the deepslate level."),
                "",
                dev.prisma.ac.gui.Lang.t("&eClick: apri", "&eClick: open")), click -> new SectionMenu(plugin, viewer, this, "antiEsp.blocks",
                dev.prisma.ac.gui.Lang.t("Anti-xray (avanzate)", "Anti-xray (advanced)")).open());

        back(27, parent);
        fillEmpty();
    }

    static String percent(double value) {
        return String.format(Locale.ROOT, "%.0f%%", value * 100);
    }
}
