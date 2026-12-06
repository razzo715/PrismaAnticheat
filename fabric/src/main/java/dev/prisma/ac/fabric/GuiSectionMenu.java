package dev.prisma.ac.fabric;

import dev.prisma.ac.gui.Lang;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Any section of the config (anti-ESP, anti-xray, mitigation...), as the plugin's SectionMenu: each key becomes
 * the button for its type: subsection (another menu), true/false (toggle), number (+/-), list (add/remove from
 * chat), text (typed in chat).
 */
final class GuiSectionMenu extends GuiMenu {

    private final GuiMenu parent;
    private final String section;
    private final String label;

    GuiSectionMenu(PrismaFabric mod, ServerPlayer viewer, GuiMenu parent, String section, String label) {
        super(mod, viewer);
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
        GuiConfig editor = mod.gui();
        List<String> header = new ArrayList<>();
        int lines = 0;
        for (String line : editor.comments(section)) {
            for (String wrapped : wrap(line, 44, "&7")) {
                if (lines++ < 18) {
                    header.add(wrapped);
                }
            }
        }
        if (lines > 18) {
            header.add(Lang.t("&8... (il resto nel config.yml)", "&8... (the rest is in config.yml)"));
        }
        set(4, item("BOOK", "&b&l" + label, header));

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
                case SECTION -> {
                    List<String> lore = help(editor, key);
                    lore.add("");
                    lore.add(Lang.t("&eClick: apri", "&eClick: open"));
                    set(slot++, item("CHEST", "&b" + key + " &7>", lore),
                            click -> new GuiSectionMenu(mod, viewer, this, path, label + " / " + key).open());
                }
                case BOOLEAN -> {
                    boolean on = editor.getBoolean(path, false);
                    set(slot++, toggle(on, key, help(editor, key)), click -> {
                        if (click.isDrop()) {
                            editor.resetToFactory(path);
                        } else {
                            editor.set(path, !on);
                        }
                        editor.saveAndApply();
                        redraw();
                    });
                }
                case NUMBER -> set(slot++, GuiParam.render(mod, path, key, null),
                        click -> GuiParam.click(mod, this, viewer, path, key, click));
                case LIST -> slot = list(editor, slot, path, key);
                case STRING -> slot = string(editor, slot, path, key);
                default -> {
                }
            }
        }
        back(36, parent);
        fillRow(0);
        fillRow(4);
    }

    private List<String> help(GuiConfig editor, String key) {
        List<String> lore = new ArrayList<>();
        for (String line : editor.keyHelp(section, key)) {
            lore.addAll(wrap(line, 42, "&7"));
        }
        return lore;
    }

    private int list(GuiConfig editor, int slot, String path, String key) {
        List<String> values = editor.getStringList(path);
        List<String> lore = new ArrayList<>();
        lore.add(Lang.t("&7Voci: &f", "&7Entries: &f") + values.size());
        for (int i = 0; i < Math.min(12, values.size()); i++) {
            lore.add("&8- &f" + values.get(i));
        }
        if (values.size() > 12) {
            lore.add(Lang.t("&8... e altre ", "&8... plus ") + (values.size() - 12));
        }
        lore.addAll(help(editor, key));
        lore.add("");
        lore.add(Lang.t("&aSinistro: aggiungi   &cDestro: togli", "&aLeft: add   &cRight: remove"));
        lore.add(Lang.t("&eQ: valori di fabbrica", "&eQ: factory defaults"));
        set(slot, item("PAPER", "&b" + key, lore), click -> {
            if (click.isDrop()) {
                editor.resetToFactory(path);
                editor.saveAndApply();
                redraw();
                return;
            }
            boolean remove = click.isRight();
            mod.chat().ask(viewer, (remove ? Lang.t("Voce da togliere da ", "Entry to remove from ")
                    : Lang.t("Voce da aggiungere a ", "Entry to add to ")) + key
                    + Lang.t("\n(piu' voci separate da spazio o virgola, es. diamond_ore emerald_ore)",
                    "\n(several entries separated by space or comma, e.g. diamond_ore emerald_ore)"), text -> {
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
                message("&7" + key + ": &f" + changed + Lang.t(" &7voci ", " &7entries ")
                        + (remove ? Lang.t("tolte", "removed") : Lang.t("aggiunte", "added")) + ".");
                open();
            }, this::open);
        });
        return slot + 1;
    }

    private int string(GuiConfig editor, int slot, String path, String key) {
        String value = editor.getString(path, "");
        List<String> lore = new ArrayList<>();
        lore.add("&f" + value);
        lore.addAll(help(editor, key));
        lore.add("");
        lore.add(Lang.t("&eClick: scrivi   &eQ: fabbrica", "&eClick: type   &eQ: default"));
        set(slot, item("OAK_SIGN", "&b" + key, lore), click -> {
            if (click.isDrop()) {
                editor.resetToFactory(path);
                editor.saveAndApply();
                redraw();
                return;
            }
            mod.chat().ask(viewer, Lang.t("Nuovo valore per ", "New value for ") + key
                    + Lang.t(" (attuale: ", " (current: ") + value + ")", text -> {
                editor.set(path, text);
                editor.saveAndApply();
                open();
            }, this::open);
        });
        return slot + 1;
    }
}
