package dev.prisma.ac.staff;

import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 0.12.1: /ban /unban /kick /freeze /vanish /sc without clashes with EssentialsX, LiteBans, AdvancedBan...
 *
 * <p>PrismaAC's commands have names of their own, which always remain: /pban /punban /pkick /pfreeze /pvanish
 * /psc (and /prismaac:...). The common names are SHORTCUTS registered on the first tick, when all plugins are
 * enabled and it is known who already uses them. For each command, {@code staffCommands.<nome>} in the config:
 * <ul>
 *   <li>{@code auto} (default): the shortcut is ours only if no other plugin uses it. Minecraft
 *       does not count: PrismaAC's /ban replaces the vanilla one, as before;</li>
 *   <li>{@code true}: always ours, even if another plugin has it;</li>
 *   <li>{@code false}: never ours.</li>
 * </ul>
 *
 * <p>Why names of our own, and not just dropping the shortcut: EssentialsX hands its commands over to every
 * other plugin that declares the same name in its plugin.yml (its "alternative commands"). With "ban" in
 * PrismaAC's plugin.yml, Essentials' /ban ended up with us anyway.
 */
public final class StaffCommandLabels {

    public enum Mode { AUTO, ALWAYS, NEVER }

    /** prefixes of Minecraft and server commands: they are not "another plugin's" */
    private static final Set<String> SERVER = Set.of("minecraft", "bukkit", "spigot", "paper");
    private static final String PREFIX = "prismaac";

    /** {plugin.yml command, config key, shortcuts...} */
    static final String[][] COMMANDS = {
            {"pban", "ban", "ban", "punish"},
            {"punban", "unban", "unban"},
            {"pkick", "kick", "kick"},
            {"pfreeze", "freeze", "freeze", "ss"},
            {"pvanish", "vanish", "vanish"},
            {"pstaffchat", "staffchat", "sc", "staffchat", "schat"},
    };

    /** shortcuts registered by us right now (also read by the messages) */
    private static final Set<String> OWNED = ConcurrentHashMap.newKeySet();

    private final org.bukkit.plugin.java.JavaPlugin plugin;
    /** shortcut -> the command that was there before ours (null = none), to put it back */
    private final Map<String, Command> replaced = new HashMap<>();
    private final Map<String, Alias> registered = new HashMap<>();
    private boolean applied;

    public StaffCommandLabels(org.bukkit.plugin.java.JavaPlugin plugin) {
        this.plugin = plugin;
    }

    // ------------------------------------------------------------------ for messages and buttons

    /**
     * The name to show for one of our commands: the shortcut if it is ours, otherwise the proper name.
     * {@code label("pfreeze")} = "freeze" or "pfreeze".
     */
    public static String label(String command) {
        for (String[] c : COMMANDS) {
            if (c[0].equals(command)) {
                for (int i = 2; i < c.length; i++) {
                    if (OWNED.contains(c[i])) {
                        return c[i];
                    }
                }
            }
        }
        return command;
    }

    /** A clickable command (alerts, buttons) that always goes to PrismaAC. */
    public static String toOurs(String line) {
        return toOurs(line, OWNED);
    }

    /**
     * "/ban Mario killaura" becomes "/pban Mario killaura" if /ban is not ours (it belongs to another plugin or
     * is off): a click on [APPLICA] must never issue a LiteBans or Essentials ban.
     */
    public static String toOurs(String line, Set<String> owned) {
        if (line == null || !line.startsWith("/")) {
            return line;
        }
        int space = line.indexOf(' ');
        String label = (space < 0 ? line.substring(1) : line.substring(1, space)).toLowerCase(Locale.ROOT);
        String base = commandOf(label);
        if (base == null || owned.contains(label)) {
            return line;
        }
        return "/" + base + (space < 0 ? "" : line.substring(space));
    }

    /** The plugin.yml command of a shortcut, or null. */
    static String commandOf(String label) {
        for (String[] c : COMMANDS) {
            for (int i = 2; i < c.length; i++) {
                if (c[i].equals(label)) {
                    return c[0];
                }
            }
        }
        return null;
    }

    public static Mode mode(String value) {
        String v = value == null ? "auto" : value.trim().toLowerCase(Locale.ROOT);
        switch (v) {
            case "true":
            case "si":
            case "yes":
            case "always":
            case "sempre":
                return Mode.ALWAYS;
            case "false":
            case "no":
            case "never":
            case "mai":
                return Mode.NEVER;
            default:
                return Mode.AUTO;
        }
    }

    /**
     * Who else has this shortcut: the plugin's name, or null. Counts the command on the bare name and every
     * {@code altroplugin:scorciatoia}; Minecraft, the server and PrismaAC do not count.
     */
    public static String rival(Map<String, Command> known, String label, Plugin us) {
        Command bare = known.get(label);
        if (bare instanceof PluginIdentifiableCommand && ((PluginIdentifiableCommand) bare).getPlugin() != us) {
            return ((PluginIdentifiableCommand) bare).getPlugin().getName();
        }
        String suffix = ":" + label;
        for (Map.Entry<String, Command> e : known.entrySet()) {
            String key = e.getKey().toLowerCase(Locale.ROOT);
            if (!key.endsWith(suffix)) {
                continue;
            }
            String prefix = key.substring(0, key.length() - suffix.length());
            if (prefix.isEmpty() || prefix.equals(PREFIX) || SERVER.contains(prefix)) {
                continue;
            }
            Command c = e.getValue();
            if (c instanceof PluginIdentifiableCommand) {
                Plugin owner = ((PluginIdentifiableCommand) c).getPlugin();
                if (owner == us) {
                    continue;
                }
                return owner.getName();
            }
            return prefix;
        }
        return null;
    }

    // ------------------------------------------------------------------ registration (main thread)

    /** On the first tick (all plugins enabled) and on every /prisma reload. */
    public void apply(FileConfiguration config) {
        Map<String, Command> known;
        try {
            known = knownCommands(commandMap());
        } catch (Throwable error) {
            plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("[comandi] mappa dei comandi non leggibile (", "[commands] command map not readable (") + error.getClass().getSimpleName()
                    + dev.prisma.ac.gui.Lang.t("): restano /pban /punban /pkick /pfreeze /pvanish /psc.", "): still available: /pban /punban /pkick /pfreeze /pvanish /psc."));
            return;
        }
        boolean again = applied;
        unregister(known);
        applied = true;
        List<String> ours = new ArrayList<>();
        List<String> left = new ArrayList<>();
        List<String> off = new ArrayList<>();
        for (String[] c : COMMANDS) {
            PluginCommand base = plugin.getCommand(c[0]);
            if (base == null) {
                continue;
            }
            Mode mode = mode(config.getString("staffCommands." + c[1], "auto"));
            for (int i = 2; i < c.length; i++) {
                String label = c[i];
                if (mode == Mode.NEVER) {
                    off.add("/" + label);
                    continue;
                }
                String rival = rival(known, label, plugin);
                if (rival != null && mode == Mode.AUTO) {
                    left.add("/" + label + " (" + rival + ")");
                    continue;
                }
                Alias alias = new Alias(label, base);
                replaced.put(label, known.get(label));
                known.put(label, alias);
                known.put(PREFIX + ":" + label, alias);
                registered.put(label, alias);
                OWNED.add(label);
                ours.add("/" + label + (rival != null ? dev.prisma.ac.gui.Lang.t(" (tolto a ", " (taken from ") + rival + ")" : ""));
            }
        }
        sync(again);
        if (!ours.isEmpty()) {
            plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("[comandi] di PrismaAC: ", "[commands] owned by PrismaAC: ") + String.join(" ", ours));
        }
        if (!left.isEmpty() || !off.isEmpty()) {
            List<String> all = new ArrayList<>(left);
            all.addAll(off);
            plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("[comandi] lasciati agli altri plugin o spenti: ", "[commands] left to other plugins or disabled: ") + String.join(", ", all)
                    + dev.prisma.ac.gui.Lang.t(". Quelli di PrismaAC restano su /pban /punban /pkick /pfreeze /pvanish /psc", ". PrismaAC's own stay on /pban /punban /pkick /pfreeze /pvanish /psc")
                    + dev.prisma.ac.gui.Lang.t(" (staffCommands nel config).", " (staffCommands in the config)."));
        }
    }

    /** On shutdown: the shortcuts are removed and whatever was there before is put back. */
    public void disable() {
        try {
            unregister(knownCommands(commandMap()));
        } catch (Throwable ignored) {
            // server shutting down: the map goes away anyway
        }
    }

    private void unregister(Map<String, Command> known) {
        for (Map.Entry<String, Alias> e : registered.entrySet()) {
            String label = e.getKey();
            Alias alias = e.getValue();
            if (known.get(label) == alias) {
                Command before = replaced.get(label);
                if (before != null) {
                    known.put(label, before);
                } else {
                    known.remove(label);
                }
            }
            if (known.get(PREFIX + ":" + label) == alias) {
                known.remove(PREFIX + ":" + label);
            }
        }
        registered.clear();
        replaced.clear();
        OWNED.clear();
    }

    private static CommandMap commandMap() throws ReflectiveOperationException {
        Object server = Bukkit.getServer();
        return (CommandMap) server.getClass().getMethod("getCommandMap").invoke(server);
    }

    /** Paper: CommandMap#getKnownCommands. Spigot: CraftCommandMap#getKnownCommands, or the protected field. */
    @SuppressWarnings("unchecked")
    static Map<String, Command> knownCommands(CommandMap map) throws ReflectiveOperationException {
        try {
            return (Map<String, Command>) map.getClass().getMethod("getKnownCommands").invoke(map);
        } catch (NoSuchMethodException old) {
            java.lang.reflect.Field f = org.bukkit.command.SimpleCommandMap.class.getDeclaredField("knownCommands");
            f.setAccessible(true);
            return (Map<String, Command>) f.get(map);
        }
    }

    /** The command suggestions in the clients' chat. */
    private static void sync(boolean players) {
        try {
            Object server = Bukkit.getServer();
            server.getClass().getMethod("syncCommands").invoke(server);
        } catch (Throwable ignored) {
            // the commands work anyway, only the suggestion is missing
        }
        if (players) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                p.updateCommands();
            }
        }
    }

    /**
     * Does the command on this label belong to PrismaAC (plugin.yml or one of our shortcuts)? So as not to send an
     * "external" command back to us (see StaffPunishments.notOurs).
     */
    public static boolean isOurs(String label, Plugin us) {
        try {
            Command c = commandMap().getCommand(label);
            return c instanceof PluginIdentifiableCommand && ((PluginIdentifiableCommand) c).getPlugin() == us;
        } catch (Throwable error) {
            PluginCommand pc = Bukkit.getPluginCommand(label);
            return pc != null && pc.getPlugin() == us;
        }
    }

    /**
     * A shortcut: passes everything to the plugin.yml command (permission, executor, suggestions). PluginCommand
     * is final: this is a Command that declares itself as belonging to PrismaAC.
     */
    private static final class Alias extends Command implements PluginIdentifiableCommand {
        private final PluginCommand base;

        Alias(String label, PluginCommand base) {
            super(label, base.getDescription(), base.getUsage(), java.util.Collections.emptyList());
            this.base = base;
            setPermission(base.getPermission());
        }

        @Override
        public boolean execute(CommandSender sender, String commandLabel, String[] args) {
            return base.execute(sender, commandLabel, args);
        }

        @Override
        public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
            return base.tabComplete(sender, alias, args);
        }

        @Override
        public Plugin getPlugin() {
            return base.getPlugin();
        }
    }
}
