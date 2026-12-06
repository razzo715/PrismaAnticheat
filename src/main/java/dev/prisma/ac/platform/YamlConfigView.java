package dev.prisma.ac.platform;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.io.Reader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A {@link ConfigView} over a YAML tree loaded with SnakeYAML (safe constructor: plain maps, lists, scalars). */
public final class YamlConfigView implements ConfigView {

    private final Map<String, Object> root;

    public YamlConfigView(Map<String, Object> root) {
        this.root = root == null ? Collections.emptyMap() : root;
    }

    public static YamlConfigView empty() {
        return new YamlConfigView(new LinkedHashMap<>());
    }

    public static YamlConfigView load(Reader reader) {
        return new YamlConfigView(asMap(new Yaml(new SafeConstructor(new LoaderOptions())).load(reader)));
    }

    public static YamlConfigView load(InputStream in) {
        return new YamlConfigView(asMap(new Yaml(new SafeConstructor(new LoaderOptions())).load(in)));
    }

    /** The tree, for platforms that edit and save it. */
    public Map<String, Object> raw() {
        return root;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (!(value instanceof Map)) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<Object, Object> e : ((Map<Object, Object>) value).entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }

    private Object get(String path) {
        if (path == null || path.isEmpty()) {
            return root;
        }
        Object node = root;
        for (String part : path.split("\\.")) {
            Map<String, Object> map = asMap(node);
            if (map == null) {
                return null;
            }
            node = map.get(part);
            if (node == null) {
                return null;
            }
        }
        return node;
    }

    @Override
    public boolean isSet(String path) {
        return get(path) != null;
    }

    @Override
    public String getString(String path, String fallback) {
        Object v = get(path);
        return v == null || v instanceof Map || v instanceof List ? fallback : String.valueOf(v);
    }

    @Override
    public boolean getBoolean(String path, boolean fallback) {
        Object v = get(path);
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof String s) {
            if (s.equalsIgnoreCase("true")) {
                return true;
            }
            if (s.equalsIgnoreCase("false")) {
                return false;
            }
        }
        return fallback;
    }

    @Override
    public int getInt(String path, int fallback) {
        Object v = get(path);
        return v instanceof Number n ? n.intValue() : fallback;
    }

    @Override
    public long getLong(String path, long fallback) {
        Object v = get(path);
        return v instanceof Number n ? n.longValue() : fallback;
    }

    @Override
    public double getDouble(String path, double fallback) {
        Object v = get(path);
        return v instanceof Number n ? n.doubleValue() : fallback;
    }

    @Override
    public boolean isNumber(String path) {
        return get(path) instanceof Number;
    }

    @Override
    public boolean isList(String path) {
        return get(path) instanceof List;
    }

    @Override
    public List<String> getStringList(String path) {
        Object v = get(path);
        if (!(v instanceof List<?> list)) {
            return new ArrayList<>();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object o : list) {
            if (o != null && !(o instanceof Map) && !(o instanceof List)) {
                out.add(String.valueOf(o));
            }
        }
        return out;
    }

    @Override
    public ConfigView section(String path) {
        Map<String, Object> map = asMap(get(path));
        return map == null ? null : new YamlConfigView(map);
    }

    @Override
    public Set<String> keys() {
        return new LinkedHashSet<>(root.keySet());
    }
}
