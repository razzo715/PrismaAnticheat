package dev.prisma.ac.gui;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.Settings;
import dev.prisma.ac.staff.ConfigEditor;
import dev.prisma.ac.staff.Text;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;

/**
 * A numeric config parameter as a menu item.
 * <pre>
 *   left            + step
 *   right           - step
 *   shift + click   type the value in chat
 *   Q (drop)        back to the default value
 * </pre>
 * The 0/1 keys (combatOnly, cancel, challenge, setback...) are toggles.
 */
public final class ParamEditor {

    private ParamEditor() {
    }

    public static ItemStack render(PrismaPlugin plugin, String path, String key, String checkName) {
        ConfigEditor editor = plugin.getStaff().getEditor();
        String sectionPath = path.substring(0, path.length() - key.length() - 1);
        boolean toggle = editor.isToggle(key);
        List<String> help = help(editor, sectionPath, key, checkName != null ? checkName : checkOf(path), toggle);
        double value = editor.getDouble(path, 0.0);
        Double factory = editor.factoryValue(path);
        boolean changed = factory != null && Math.abs(factory - value) > 1e-9;

        List<String> lore = new ArrayList<>();
        if (toggle) {
            boolean on = value >= 0.5;
            lore.add(on ? Lang.t("&a&lACCESO &8(1)", "&a&lON &8(1)") : Lang.t("&c&lSPENTO &8(0)", "&c&lOFF &8(0)"));
            if (factory != null) {
                lore.add(Lang.t("&8Fabbrica: ", "&8Default: ") + (factory >= 0.5 ? Lang.t("acceso", "on") : Lang.t("spento", "off")));
            }
            if (!help.isEmpty()) {
                lore.add("");
            }
            for (String line : help) {
                lore.addAll(Text.wrap(line, 42, "&7"));
            }
            lore.add("");
            lore.add("&eClick: " + (on ? Lang.t("spegni", "turn off") : Lang.t("accendi", "turn on")));
            lore.add(Lang.t("&eQ: valore di fabbrica", "&eQ: default value"));
            return Items.glow(Items.of(on ? "LEVER" : "TRIPWIRE_HOOK", (on ? "&a" : "&7") + key, lore), on);
        }

        lore.add(Lang.t("&7Valore: &f", "&7Value: &f") + Text.number(value)
                + (changed ? Lang.t(" &e(modificato)", " &e(changed)") : ""));
        if (factory != null) {
            lore.add(Lang.t("&8Fabbrica: ", "&8Default: ") + Text.number(factory));
        } else {
            lore.add(Lang.t("&8Non e' nel config di fabbrica", "&8Not in the default config"));
        }
        if (checkName != null && Settings.isScaledKey(key)) {
            double factor = plugin.getSettings().getSensitivityFactor(checkName);
            if (Math.abs(factor - 1.0) > 1e-9) {
                lore.add(Lang.t("&8Con la sensibilita' attuale: &f", "&8With the current sensitivity: &f")
                        + Text.number(value * factor) + " &8(x" + Text.number(factor) + ")");
            }
        }
        if (!help.isEmpty()) {
            lore.add("");
            for (String line : help) {
                lore.addAll(Text.wrap(line, 42, "&7"));
            }
        }
        double step = ConfigEditor.niceStep(value, editor.isInteger(path));
        lore.add("");
        lore.add(Lang.t("&aSinistro: +", "&aLeft: +") + Text.number(step)
                + Lang.t("   &cDestro: -", "   &cRight: -") + Text.number(step));
        lore.add(Lang.t("&eShift+click: scrivi il valore", "&eShift+click: type the value"));
        lore.add(Lang.t("&eQ: valore di fabbrica", "&eQ: default value"));
        return Items.of(changed ? "REDSTONE" : "PAPER", "&b" + key, lore);
    }

    /**
     * 0.12.1: the parameter's explanation in the menu language (lang/it.yml, lang/en.yml: what it does, what changes
     * when raising or lowering it). Without a written explanation the config.yml comment remains, as before.
     */
    static List<String> help(ConfigEditor editor, String sectionPath, String key, String check, boolean toggle) {
        Lang.Param explained = check == null ? null : Lang.param(check, key);
        if (explained != null) {
            return Lang.paramLines(explained, toggle);
        }
        return editor.keyHelp(sectionPath, key);
    }

    /** "checks.fly.maxBuffer" -> "fly"; null outside the checks. */
    static String checkOf(String path) {
        if (!path.startsWith("checks.")) {
            return null;
        }
        String rest = path.substring("checks.".length());
        int dot = rest.indexOf('.');
        return dot > 0 && rest.indexOf('.', dot + 1) < 0 ? rest.substring(0, dot) : null;
    }

    /** Handles the click; at the end redraws {@code menu} (or reopens it after the chat). */
    public static void click(PrismaPlugin plugin, Menu menu, Player viewer, String path, String key, ClickType type) {
        ConfigEditor editor = plugin.getStaff().getEditor();
        if (type == ClickType.DROP || type == ClickType.CONTROL_DROP) {
            editor.resetToFactory(path);
            editor.saveAndApply();
            menu.redraw();
            return;
        }
        double value = editor.getDouble(path, 0.0);
        if (editor.isToggle(key)) {
            editor.setNumber(path, value >= 0.5 ? 0 : 1);
            editor.saveAndApply();
            menu.redraw();
            return;
        }
        if (type.isShiftClick()) {
            plugin.getStaff().getChat().ask(viewer,
                    Lang.t("Nuovo valore per ", "New value for ") + key + Lang.t(" (attuale ", " (now ")
                            + Text.number(value) + ")",
                    text -> {
                        Double parsed = parse(text);
                        Double factory = editor.factoryValue(path);
                        boolean mayBeNegative = value < 0 || (factory != null && factory < 0);
                        if (parsed == null) {
                            viewer.sendMessage(Text.color(Lang.t("&cNon e' un numero: ", "&cNot a number: ") + text));
                        } else if (parsed < 0 && !mayBeNegative) {
                            viewer.sendMessage(Text.color("&c" + key + Lang.t(" non puo' essere negativo.", " cannot be negative.")));
                        } else {
                            editor.setNumber(path, parsed);
                            editor.saveAndApply();
                            viewer.sendMessage(Text.color("&a" + key + " = " + Text.number(editor.getDouble(path, parsed))));
                        }
                        menu.open();
                    },
                    menu::open);
            return;
        }
        double step = ConfigEditor.niceStep(value, editor.isInteger(path));
        double next = type.isRightClick() ? value - step : value + step;
        Double factory = editor.factoryValue(path);
        boolean mayBeNegative = value < 0 || (factory != null && factory < 0);
        if (!mayBeNegative && next < 0) {
            next = 0;
        }
        editor.setNumber(path, next);
        editor.saveAndApply();
        menu.redraw();
    }

    /** A finite number (no NaN/Infinity), with a comma or a dot. */
    public static Double parse(String text) {
        try {
            double value = Double.parseDouble(text.trim().replace(',', '.'));
            return Double.isFinite(value) ? value : null;
        } catch (NumberFormatException error) {
            return null;
        }
    }
}
