package dev.prisma.ac.compat;

import dev.prisma.ac.platform.ConfigView;
import org.bukkit.configuration.ConfigurationSection;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** {@link ConfigView} over a Bukkit configuration section. */
public final class BukkitConfigView implements ConfigView {

    private final ConfigurationSection section;

    public BukkitConfigView(ConfigurationSection section) {
        this.section = section;
    }

    @Override
    public boolean isSet(String path) {
        return section.isSet(path);
    }

    @Override
    public String getString(String path, String fallback) {
        return section.getString(path, fallback);
    }

    @Override
    public boolean getBoolean(String path, boolean fallback) {
        return section.getBoolean(path, fallback);
    }

    @Override
    public int getInt(String path, int fallback) {
        return section.getInt(path, fallback);
    }

    @Override
    public long getLong(String path, long fallback) {
        return section.getLong(path, fallback);
    }

    @Override
    public double getDouble(String path, double fallback) {
        return section.getDouble(path, fallback);
    }

    @Override
    public boolean isNumber(String path) {
        return section.isDouble(path) || section.isInt(path) || section.isLong(path);
    }

    @Override
    public boolean isList(String path) {
        return section.isList(path);
    }

    @Override
    public List<String> getStringList(String path) {
        return section.getStringList(path);
    }

    @Override
    public ConfigView section(String path) {
        ConfigurationSection child = section.getConfigurationSection(path);
        return child == null ? null : new BukkitConfigView(child);
    }

    @Override
    public Set<String> keys() {
        return new LinkedHashSet<>(section.getKeys(false));
    }
}
