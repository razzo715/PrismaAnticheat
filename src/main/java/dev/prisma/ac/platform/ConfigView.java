package dev.prisma.ac.platform;

import java.util.List;
import java.util.Set;

/**
 * A read-only view of a YAML configuration, independent of the server platform: Bukkit wraps its
 * ConfigurationSection, Fabric reads the file with SnakeYAML ({@link YamlConfigView}). Paths use dots
 * ({@code checks.reach.maxBuffer}).
 */
public interface ConfigView {

    boolean isSet(String path);

    String getString(String path, String fallback);

    boolean getBoolean(String path, boolean fallback);

    int getInt(String path, int fallback);

    long getLong(String path, long fallback);

    double getDouble(String path, double fallback);

    /** true if the value at the path is a number (int, long or double). */
    boolean isNumber(String path);

    boolean isList(String path);

    /** The list at the path as strings (empty if missing). */
    List<String> getStringList(String path);

    /** The section at the path, or null if it is missing or not a section. */
    ConfigView section(String path);

    /** The direct children of this section. */
    Set<String> keys();

    default String getString(String path) {
        return getString(path, null);
    }

    default boolean isSection(String path) {
        return section(path) != null;
    }
}
