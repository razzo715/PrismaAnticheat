package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.gui.ParamEditor;
import dev.prisma.ac.staff.ConfigEditor;
import dev.prisma.ac.staff.Text;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Any section of the config (the anti-ESP and its subsections:
 * entities, blocks, health, equipment...). Each key becomes the right button
 * for its type:
 * <ul>
 *   <li>subsection: another identical menu opens;</li>
 *   <li>true/false: toggle;</li>
 *   <li>number: +/- like the check parameters;</li>
 *   <li>list (e.g. the ores to hide): add/remove from chat;</li>
 *   <li>text: {@code mode} toggles hide/fake, the others are typed in chat.</li>
 * </ul>
 */
public final class SectionMenu extends Menu {

    private final Menu parent;
    private final String section;
    private final String label;

    public SectionMenu(PrismaPlugin plugin, Player viewer, Menu parent, String section, String label) {
        super(plugin, viewer);
        this.parent = parent;
        this.section = section;
        this.label = label;
    }

    @Override
    protected String title() {
        return "&8" + label;
    }

    @Override
    protected int rows() {
        return 5;
    }

    @Override
    protected void build() {
        ConfigEditor editor = plugin.getStaff().getEditor();
        List<String> header = new ArrayList<>();
        int lines = 0;
        for (String line : editor.comments(section)) {
            for (String wrapped : Text.wrap(line, 44, "&7")) {
                if (lines++ < 18) {
                    header.add(wrapped);
                }
            }
        }
        if (lines > 18) {
            header.add(dev.prisma.ac.gui.Lang.t("&8... (il resto nel config.yml)", "&8... (the rest is in config.yml)"));
        }
        set(4, Items.of("BOOK", "&b&l" + label, header));

        int slot = 9;
        for (String key : editor.keys(section)) {
            if (slot > 35) {
                break;
            }
            String path = section + "." + key;
            if (path.equals("antiEsp.blocks.mode")) {
                continue; // removed: only the mode with fake ores remains
            }
            switch (editor.kind(path)) {
                case SECTION: {
                    List<String> lore = help(editor, key);
                    lore.add("");
                    lore.add(dev.prisma.ac.gui.Lang.t("&eClick: apri", "&eClick: open"));
                    set(slot++, Items.of("CHEST", "&b" + key + " &7>", lore),
                            click -> new SectionMenu(plugin, viewer, this, path, label + " / " + key).open());
                    break;
                }
                case BOOLEAN: {
                    boolean on = editor.getBoolean(path, false);
                    set(slot++, Items.toggle(on, key, help(editor, key)), click -> {
                        if (click == ClickType.DROP || click == ClickType.CONTROL_DROP) {
                            editor.resetToFactory(path);
                        } else {
                            editor.set(path, !on);
                        }
                        editor.saveAndApply();
                        redraw();
                    });
                    break;
                }
                case NUMBER:
                    set(slot++, ParamEditor.render(plugin, path, key, null),
                            click -> ParamEditor.click(plugin, this, viewer, path, key, click));
                    break;
                case LIST:
                    slot = list(editor, slot, path, key);
                    break;
                case STRING:
                    slot = string(editor, slot, path, key);
                    break;
                default:
                    break;
            }
        }
        back(36, parent);
        fillRow(0);
        fillRow(4);
    }

    private List<String> help(ConfigEditor editor, String key) {
        List<String> lore = new ArrayList<>();
        for (String line : editor.keyHelp(section, key)) {
            lore.addAll(Text.wrap(line, 42, "&7"));
        }
        return lore;
    }

    private int list(ConfigEditor editor, int slot, String path, String key) {
        List<String> values = editor.getStringList(path);
        List<String> lore = new ArrayList<>();
        lore.add(dev.prisma.ac.gui.Lang.t("&7Voci: &f", "&7Entries: &f") + values.size());
        for (int i = 0; i < Math.min(12, values.size()); i++) {
            lore.add("&8- &f" + values.get(i));
        }
        if (values.size() > 12) {
            lore.add(dev.prisma.ac.gui.Lang.t("&8... e altre ", "&8... plus ") + (values.size() - 12));
        }
        lore.addAll(help(editor, key));
        lore.add("");
        lore.add(dev.prisma.ac.gui.Lang.t("&aSinistro: aggiungi   &cDestro: togli", "&aLeft: add   &cRight: remove"));
        lore.add(dev.prisma.ac.gui.Lang.t("&eQ: valori di fabbrica", "&eQ: factory defaults"));
        set(slot, Items.of("PAPER", "&b" + key, lore), click -> {
            if (click == ClickType.DROP || click == ClickType.CONTROL_DROP) {
                editor.resetToFactory(path);
                editor.saveAndApply();
                redraw();
                return;
            }
            boolean remove = click.isRightClick();
            chat().ask(viewer, (remove ? dev.prisma.ac.gui.Lang.t("Voce da togliere da ", "Entry to remove from ") : dev.prisma.ac.gui.Lang.t("Voce da aggiungere a ", "Entry to add to ")) + key
                    + dev.prisma.ac.gui.Lang.t("\n(piu' voci separate da spazio o virgola, es. diamond_ore emerald_ore)", "\n(several entries separated by space or comma, e.g. diamond_ore emerald_ore)"), text -> {
                List<String> updated = new ArrayList<>(editor.getStringList(path));
                int changed = 0;
                for (String raw : text.split("[,\\s]+")) {
                    String value = raw.trim().toLowerCase(Locale.ROOT);
                    if (value.isEmpty()) {
                        continue;
                    }
                    if (remove ? updated.remove(value) : (!updated.contains(value) && updated.add(value))) {
                        changed++;
                    }
                }
                if (changed > 0) {
                    editor.set(path, updated);
                    editor.saveAndApply();
                }
                viewer.sendMessage(Text.color("&7" + key + ": &f" + changed + dev.prisma.ac.gui.Lang.t(" &7voci ", " &7entries ")
                        + (remove ? dev.prisma.ac.gui.Lang.t("tolte", "removed") : dev.prisma.ac.gui.Lang.t("aggiunte", "added")) + "."));
                open();
            }, this::open);
        });
        return slot + 1;
    }

    private int string(ConfigEditor editor, int slot, String path, String key) {
        String value = editor.getString(path, "");
        List<String> lore = new ArrayList<>();
        lore.add("&f" + value);
        lore.addAll(help(editor, key));
        lore.add("");
        lore.add(dev.prisma.ac.gui.Lang.t("&eClick: scrivi   &eQ: fabbrica", "&eClick: type   &eQ: default"));
        set(slot, Items.of("OAK_SIGN", "&b" + key, lore), click -> {
            if (click == ClickType.DROP || click == ClickType.CONTROL_DROP) {
                editor.resetToFactory(path);
                editor.saveAndApply();
                redraw();
                return;
            }
            chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Nuovo valore per ", "New value for ") + key + dev.prisma.ac.gui.Lang.t(" (attuale: ", " (current: ") + value + ")", text -> {
                editor.set(path, text);
                editor.saveAndApply();
                open();
            }, this::open);
        });
        return slot + 1;
    }
}
