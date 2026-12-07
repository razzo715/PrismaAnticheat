package dev.prisma.ac.staff;

import dev.prisma.ac.log.DataFiles;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Reads PrismaAC's data YAML files on Bukkit, with the keys of older builds read under their new names. */
final class DataYaml {

    private DataYaml() {
    }

    /** Like {@link YamlConfiguration#load(File)}, after {@link DataFiles#upgradeText}. */
    static YamlConfiguration load(File file, DataFiles.Kind kind) throws IOException, InvalidConfigurationException {
        String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        String upgraded = DataFiles.upgradeText(kind, text);
        YamlConfiguration yml = new YamlConfiguration();
        yml.loadFromString(upgraded != null ? upgraded : text);
        return yml;
    }
}
