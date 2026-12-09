package sim;

import dev.prisma.ac.client.ClientChannelService;
import dev.prisma.ac.compat.ConfigUpgrade;
import dev.prisma.ac.gui.Theme;
import dev.prisma.ac.modcheck.SignProbe;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * config.yml version 63, the ladder ids, a step's reason key, gui.theme, client-brand.mode and the
 * modcheck notice prefix under their English names; the old values still read (inside bancoUnita).
 */
public final class ConfigUpgradeBench {

    private ConfigUpgradeBench() {
    }

    /** A version 62 config.yml with the Italian ids and values, and the admin's own values. */
    private static final String OLD = String.join("\n",
            "config-version: 62",
            "gui:",
            "  theme: Scuro",
            "  language: it",
            "client-brand:",
            "  mode: avvisa",
            "punish:",
            "  enabled: true",
            "  ladder:",
            "    avviso:",
            "      vl: 12",
            "      command: \"say %player% custom\"",
            "    espulsione:",
            "      vl: 30",
            "      motivo: movimento",
            "    ban-temporaneo:",
            "      vl: 60",
            "      builtInBan: true",
            "      banMinutes: 720",
            "      reason: \"Mine\"",
            "    ban:",
            "      vl: 100",
            "      builtInBan: true",
            "      banMinutes: 0",
            "      reason: \"Cheating\"",
            "    ban-grave:",
            "      vl: 200",
            "      motivo: killaura",
            "checks:",
            "  modcheck:",
            "    keys:",
            "    - \"Meteor Client=key.meteor-client.open-gui\"",
            "    - \"OpSec (protezione)=avviso:opsec.config.title\"",
            "");

    public static void run(BiConsumer<String, Boolean> expect) {
        try {
            YamlConfiguration jar = jar("config.yml");
            YamlConfiguration jarItalian = jar("lang/config-it.yml");
            italian(expect, jar);
            english(expect, jar);
            ladders(expect, jar);
            aliases(expect);
            shipped(expect, jar, "config.yml");
            shipped(expect, jarItalian, "config-it.yml");
            rnn(expect, jar, jarItalian);
        } catch (Exception broken) {
            expect.accept("config 63: (" + broken + ")", false);
        }
    }

    /**
     * A server's config.yml as getConfig() gives it: the file, with the jar's config.yml as defaults behind it (a
     * read that finds nothing in the file falls back to the jar's value).
     */
    private static YamlConfiguration server(String text, YamlConfiguration jar) throws Exception {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.loadFromString(text);
        cfg.setDefaults(jar);
        return cfg;
    }

    /** What the saved file holds: the config written and read back, with no defaults behind it. */
    private static YamlConfiguration saved(YamlConfiguration cfg) throws Exception {
        YamlConfiguration file = new YamlConfiguration();
        file.loadFromString(cfg.saveToString());
        return file;
    }

    /** 62 -> 63 with the Italian values: renamed, the admin's values kept, the jar's ladder not added. */
    private static void italian(BiConsumer<String, Boolean> expect, YamlConfiguration jar) throws Exception {
        YamlConfiguration cfg = server(OLD, jar);
        int changed = ConfigUpgrade.to63(cfg);
        int added = ConfigUpgrade.addMissing(cfg, jar);
        ConfigurationSection ladder = cfg.getConfigurationSection(ConfigUpgrade.LADDER);
        List<String> ids = ladder == null ? List.of() : new ArrayList<>(ladder.getKeys(false));
        expect.accept("config 63: ladder ids avviso/espulsione/ban-temporaneo -> warning/kick/tempban, order kept "
                + ids, ids.equals(List.of("warning", "kick", "tempban", "ban", "ban-grave")));
        expect.accept("config 63: the admin's step values stay, motivo -> reasonId",
                cfg.getInt("punish.ladder.warning.vl") == 12
                        && "say %player% custom".equals(cfg.getString("punish.ladder.warning.command"))
                        && cfg.getInt("punish.ladder.kick.vl") == 30
                        && "movimento".equals(cfg.getString("punish.ladder.kick.reasonId"))
                        && !cfg.isSet("punish.ladder.kick.motivo")
                        && cfg.getInt("punish.ladder.tempban.banMinutes") == 720
                        && "Mine".equals(cfg.getString("punish.ladder.tempban.reason"))
                        && "killaura".equals(cfg.getString("punish.ladder.ban-grave.reasonId"))
                        && !cfg.isSet("punish.ladder.ban-grave.motivo"));
        expect.accept("config 63: the jar's steps are not added next to the server's ladder",
                ladder != null && ladder.getKeys(false).size() == 5 && !cfg.isSet("punish.ladder.kick.command")
                        && added > 0 && cfg.getBoolean("punish.dryRun", false));
        List<String> keys = cfg.getStringList("checks.modcheck.keys");
        expect.accept("config 63: gui.theme Scuro -> dark, client-brand.mode avvisa -> alert, avviso: -> notice: ("
                        + changed + " changes)",
                "dark".equals(cfg.getString("gui.theme")) && "alert".equals(cfg.getString("client-brand.mode"))
                        && "it".equals(cfg.getString("gui.language"))
                        && keys.equals(List.of("Meteor Client=key.meteor-client.open-gui",
                        "OpSec (protezione)=notice:opsec.config.title"))
                        && changed == 8);
        YamlConfiguration file = saved(cfg);
        ConfigurationSection fileLadder = file.getConfigurationSection(ConfigUpgrade.LADDER);
        expect.accept("config 63: the saved file has the server's five steps and their values",
                fileLadder != null
                        && new ArrayList<>(fileLadder.getKeys(false)).equals(
                        List.of("warning", "kick", "tempban", "ban", "ban-grave"))
                        && file.getInt("punish.ladder.warning.vl") == 12
                        && "movimento".equals(file.getString("punish.ladder.kick.reasonId"))
                        && !file.isSet("punish.ladder.kick.command")
                        && file.getInt("punish.ladder.tempban.banMinutes") == 720);
        String once = cfg.saveToString();
        int again = ConfigUpgrade.to63(cfg) + ConfigUpgrade.addMissing(cfg, jar);
        expect.accept("config 63: a second pass changes nothing", again == 0 && cfg.saveToString().equals(once));
    }

    /** Values already English (and a server whose ladder has both an old and a new id): nothing touched. */
    private static void english(BiConsumer<String, Boolean> expect, YamlConfiguration jar) throws Exception {
        YamlConfiguration cfg = server(String.join("\n",
                "gui:",
                "  theme: classic",
                "client-brand:",
                "  mode: \"off\"",
                "punish:",
                "  ladder:",
                "    avviso:",
                "      vl: 5",
                "      command: \"say old\"",
                "    warning:",
                "      vl: 10",
                "      reasonId: movement",
                "    tempban:",
                "      vl: 50",
                "      motivo: xray",
                "      reasonId: killaura",
                "checks:",
                "  modcheck:",
                "    keys:",
                "    - \"OpSec (protection)=notice:opsec.config.title\"",
                ""), jar);
        String before = cfg.saveToString();
        int changed = ConfigUpgrade.to63(cfg);
        expect.accept("config 63: English values, a taken id and a step with both keys are left as they are",
                changed == 0 && cfg.saveToString().equals(before));
        expect.accept("config 63: the step's reasonId wins over an old motivo next to it",
                "killaura".equals(ConfigUpgrade.stepReasonId(cfg.getConfigurationSection("punish.ladder.tempban")))
                        && "movement".equals(ConfigUpgrade.stepReasonId(cfg.getConfigurationSection("punish.ladder.warning"))));
    }

    /**
     * A server whose file has no ladder (only the jar's, as defaults) gets the jar's steps written to its file; one
     * with an empty ladder keeps it empty.
     */
    private static void ladders(BiConsumer<String, Boolean> expect, YamlConfiguration jar) throws Exception {
        YamlConfiguration none = server("config-version: 62\npunish:\n  enabled: true\n", jar);
        int changed = ConfigUpgrade.to63(none);
        ConfigUpgrade.addMissing(none, jar);
        YamlConfiguration noneFile = saved(none);
        ConfigurationSection got = noneFile.getConfigurationSection(ConfigUpgrade.LADDER);
        expect.accept("config 63: no ladder in the file -> the jar's four steps written to it and read back",
                changed == 0 && got != null
                        && new ArrayList<>(got.getKeys(false)).equals(List.of("warning", "kick", "tempban", "ban"))
                        && noneFile.getInt("punish.ladder.kick.vl") == jar.getInt("punish.ladder.kick.vl")
                        && jar.getString("punish.ladder.kick.command").equals(
                        noneFile.getString("punish.ladder.kick.command"))
                        && noneFile.getBoolean("punish.enabled", false));
        YamlConfiguration empty = server("punish:\n  ladder: {}\n", jar);
        ConfigUpgrade.to63(empty);
        ConfigUpgrade.addMissing(empty, jar);
        ConfigurationSection kept = saved(empty).getConfigurationSection(ConfigUpgrade.LADDER);
        expect.accept("config 63: an empty ladder in the file stays empty",
                kept != null && kept.getKeys(false).isEmpty());
    }

    /** The old values still read where a config was not upgraded (Fabric, a part pasted by hand). */
    private static void aliases(BiConsumer<String, Boolean> expect) throws Exception {
        expect.accept("config 63: gui.theme classico/classic -> classic, scuro/dark/missing -> dark",
                !Theme.isDark("classico") && !Theme.isDark(" Classic ") && Theme.isDark("scuro") && Theme.isDark("dark")
                        && Theme.isDark(null));
        expect.accept("config 63: client-brand.mode osserva/avvisa/spento read as observe/alert/off",
                ClientChannelService.Mode.parse("osserva") == ClientChannelService.Mode.OBSERVE
                        && ClientChannelService.Mode.parse("AVVISA") == ClientChannelService.Mode.ALERT
                        && ClientChannelService.Mode.parse("spento") == ClientChannelService.Mode.OFF
                        && ClientChannelService.Mode.parse("alert") == ClientChannelService.Mode.ALERT
                        && ClientChannelService.Mode.parse("off") == ClientChannelService.Mode.OFF
                        && ClientChannelService.Mode.parse(null) == ClientChannelService.Mode.OBSERVE);
        YamlConfiguration step = new YamlConfiguration();
        step.loadFromString("motivo: movimento\n");
        SignProbe.Key old = SignProbe.Key.parse("OpSec=avviso:opsec.config.title");
        SignProbe.Key fresh = SignProbe.Key.parse("OpSec=notice:opsec.config.title");
        expect.accept("config 63: a step's motivo and the modcheck avviso: prefix still read",
                "movimento".equals(ConfigUpgrade.stepReasonId(step)) && "".equals(ConfigUpgrade.stepReasonId(null))
                        && old != null && old.notice && old.key.equals("opsec.config.title")
                        && fresh != null && fresh.notice && fresh.key.equals("opsec.config.title"));
    }

    /** The jar's own files: English ids and values only. */
    private static void shipped(BiConsumer<String, Boolean> expect, YamlConfiguration jar, String name) {
        ConfigurationSection ladder = jar.getConfigurationSection(ConfigUpgrade.LADDER);
        boolean noOldKey = ladder != null;
        if (ladder != null) {
            for (String id : ladder.getKeys(false)) {
                noOldKey &= !jar.isSet(ConfigUpgrade.LADDER + "." + id + "." + ConfigUpgrade.OLD_STEP_REASON);
            }
        }
        expect.accept("config 63: " + name + " ships warning/kick/tempban/ban, theme dark, mode observe, notice:",
                ladder != null && new ArrayList<>(ladder.getKeys(false)).equals(List.of("warning", "kick", "tempban", "ban"))
                        && noOldKey && "dark".equals(jar.getString("gui.theme"))
                        && "observe".equals(jar.getString("client-brand.mode"))
                        && jar.getStringList("checks.modcheck.keys").stream().anyMatch(k -> k.contains("=notice:"))
                        && jar.getStringList("checks.modcheck.keys").stream().noneMatch(k -> k.contains("=avviso:"))
                        && ConfigUpgrade.to63(jar) == 0);
    }

    /** 63 -> 64: the rnn rule 2 of 2 (0.12.2's factory) becomes the jar's 3 of 3; an admin's own rule stays. */
    private static void rnn(BiConsumer<String, Boolean> expect, YamlConfiguration jar, YamlConfiguration jarItalian)
            throws Exception {
        expect.accept("config 64: config.yml and config-it.yml ship rnn 3 of 3",
                jar.getInt(ConfigUpgrade.RNN_HISTORY) == 3 && jar.getInt(ConfigUpgrade.RNN_NEEDED) == 3
                        && jarItalian.getInt(ConfigUpgrade.RNN_HISTORY) == 3 && jarItalian.getInt(ConfigUpgrade.RNN_NEEDED) == 3
                        && jar.getInt("config-version") == 64 && jarItalian.getInt("config-version") == 64);
        YamlConfiguration factory = server("checks:\n  rnn:\n    history: 2\n    needed: 2\n", jar);
        int changed = ConfigUpgrade.to64(factory, jar);
        YamlConfiguration file = saved(factory);
        expect.accept("config 64: rnn 2 of 2 -> 3 of 3", changed == 2
                && file.getInt(ConfigUpgrade.RNN_HISTORY) == 3 && file.getInt(ConfigUpgrade.RNN_NEEDED) == 3);
        YamlConfiguration mx = server("checks:\n  rnn:\n    history: 1\n    needed: 1\n", jar);
        YamlConfiguration loose = server("checks:\n  rnn:\n    history: 2\n    needed: 1\n", jar);
        boolean kept = ConfigUpgrade.to64(mx, jar) == 0 && ConfigUpgrade.to64(loose, jar) == 0
                && saved(mx).getInt(ConfigUpgrade.RNN_HISTORY) == 1 && saved(mx).getInt(ConfigUpgrade.RNN_NEEDED) == 1
                && saved(loose).getInt(ConfigUpgrade.RNN_HISTORY) == 2 && saved(loose).getInt(ConfigUpgrade.RNN_NEEDED) == 1;
        expect.accept("config 64: an admin's own rnn rule (1 of 1, 1 of 2) stays", kept);
        YamlConfiguration none = server("checks:\n  rnn:\n    enabled: true\n", jar);
        expect.accept("config 64: no rnn rule in the file, nothing written", ConfigUpgrade.to64(none, jar) == 0
                && !saved(none).isSet(ConfigUpgrade.RNN_HISTORY) && !saved(none).isSet(ConfigUpgrade.RNN_NEEDED));
    }

    private static YamlConfiguration jar(String resource) throws Exception {
        try (InputStream in = ConfigUpgradeBench.class.getClassLoader().getResourceAsStream(resource)) {
            YamlConfiguration yml = new YamlConfiguration();
            yml.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            return yml;
        }
    }
}
