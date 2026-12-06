package dev.prisma.ac.fabric;

import dev.prisma.ac.Settings;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.gui.Levels;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;

/**
 * A numeric config parameter as a menu item, as the plugin's ParamEditor: left + step, right - step, shift+click
 * types the value in chat, Q (drop) puts the default value back. The 0/1 keys are toggles.
 */
final class GuiParam {

    private GuiParam() {
    }

    static ItemStack render(PrismaFabric mod, String path, String key, String checkName) {
        GuiConfig editor = mod.gui();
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
                lore.addAll(GuiMenu.wrap(line, 42, "&7"));
            }
            lore.add("");
            lore.add("&eClick: " + (on ? Lang.t("spegni", "turn off") : Lang.t("accendi", "turn on")));
            lore.add(Lang.t("&eQ: valore di fabbrica", "&eQ: default value"));
            return GuiMenu.glow(GuiMenu.item(on ? "LEVER" : "TRIPWIRE_HOOK", (on ? "&a" : "&7") + key, lore), on);
        }

        lore.add(Lang.t("&7Valore: &f", "&7Value: &f") + Levels.number(value)
                + (changed ? Lang.t(" &e(modificato)", " &e(changed)") : ""));
        if (factory != null) {
            lore.add(Lang.t("&8Fabbrica: ", "&8Default: ") + Levels.number(factory));
        } else {
            lore.add(Lang.t("&8Non e' nel config di fabbrica", "&8Not in the default config"));
        }
        if (checkName != null && Settings.isScaledKey(key)) {
            double factor = mod.settings().getSensitivityFactor(checkName);
            if (Math.abs(factor - 1.0) > 1e-9) {
                lore.add(Lang.t("&8Con la sensibilita' attuale: &f", "&8With the current sensitivity: &f")
                        + Levels.number(value * factor) + " &8(x" + Levels.number(factor) + ")");
            }
        }
        if (!help.isEmpty()) {
            lore.add("");
            for (String line : help) {
                lore.addAll(GuiMenu.wrap(line, 42, "&7"));
            }
        }
        double step = GuiConfig.niceStep(value, editor.isInteger(path));
        lore.add("");
        lore.add(Lang.t("&aSinistro: +", "&aLeft: +") + Levels.number(step)
                + Lang.t("   &cDestro: -", "   &cRight: -") + Levels.number(step));
        lore.add(Lang.t("&eShift+click: scrivi il valore", "&eShift+click: type the value"));
        lore.add(Lang.t("&eQ: valore di fabbrica", "&eQ: default value"));
        return GuiMenu.item(changed ? "REDSTONE" : "PAPER", "&b" + key, lore);
    }

    /** The explanation in the menu language (lang files), otherwise the config.yml comment. */
    private static List<String> help(GuiConfig editor, String sectionPath, String key, String check, boolean toggle) {
        Lang.Param explained = check == null ? null : Lang.param(check, key);
        if (explained != null) {
            return Lang.paramLines(explained, toggle);
        }
        return editor.keyHelp(sectionPath, key);
    }

    /** "checks.fly.maxBuffer" -> "fly"; null outside the checks. */
    private static String checkOf(String path) {
        if (!path.startsWith("checks.")) {
            return null;
        }
        String rest = path.substring("checks.".length());
        int dot = rest.indexOf('.');
        return dot > 0 && rest.indexOf('.', dot + 1) < 0 ? rest.substring(0, dot) : null;
    }

    /** Handles the click; at the end redraws {@code menu} (or reopens it after the chat). */
    static void click(PrismaFabric mod, GuiMenu menu, ServerPlayer viewer, String path, String key, GuiMenu.Click click) {
        GuiConfig editor = mod.gui();
        if (click.isDrop()) {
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
        Double factory = editor.factoryValue(path);
        boolean mayBeNegative = value < 0 || (factory != null && factory < 0);
        if (click.isShift()) {
            mod.chat().ask(viewer, Lang.t("Nuovo valore per ", "New value for ") + key + Lang.t(" (attuale ", " (now ")
                    + Levels.number(value) + ")", text -> {
                Double parsed = parse(text);
                if (parsed == null) {
                    send(viewer, Lang.t("&cNon e' un numero: ", "&cNot a number: ") + text);
                } else if (parsed < 0 && !mayBeNegative) {
                    send(viewer, "&c" + key + Lang.t(" non puo' essere negativo.", " cannot be negative."));
                } else {
                    editor.setNumber(path, parsed);
                    editor.saveAndApply();
                    send(viewer, "&a" + key + " = " + Levels.number(editor.getDouble(path, parsed)));
                }
                menu.open();
            }, menu::open);
            return;
        }
        double step = GuiConfig.niceStep(value, editor.isInteger(path));
        double next = click.isRight() ? value - step : value + step;
        if (!mayBeNegative && next < 0) {
            next = 0;
        }
        editor.setNumber(path, next);
        editor.saveAndApply();
        menu.redraw();
    }

    /** A finite number (no NaN/Infinity), with a comma or a dot. */
    static Double parse(String text) {
        try {
            double value = Double.parseDouble(text.trim().replace(',', '.'));
            return Double.isFinite(value) ? value : null;
        } catch (NumberFormatException error) {
            return null;
        }
    }

    static void send(ServerPlayer player, String text) {
        player.sendSystemMessage(FabricPlatform.text(text));
    }
}
