package dev.prisma.ac.fabric;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.log.StaffAudit;
import net.minecraft.server.level.ServerPlayer;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.comments.CommentLine;
import org.yaml.snakeyaml.comments.CommentType;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.representer.Representer;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads and writes config.yml for the settings menu, as the plugin's ConfigEditor: the file stays the source of
 * truth, each click writes the value, saves and applies. The file is edited as a YAML node tree with its comments
 * (the same way Bukkit keeps them), so the explanations stay in place. The jar's config.yml gives the default values
 * ("default: 4") and the reset button; lang/config-it.yml the Italian explanations. Main thread only.
 */
final class GuiConfig {

    /** 0/1 keys that become toggles in the GUI. */
    private static final Set<String> TOGGLES = Set.of(
            "combatOnly", "cancel", "challenge", "setback", "punishable", "autoPunish", "alerts",
            "alertProtection", "alertNoResponse", "tickOrder", "damage", "invisible", "standalone", "ignoreAfterDamage");

    /** Keys handled by the buttons at the top of a check's menu, not by the parameter list. */
    private static final Set<String> MANAGED = Set.of(
            "enabled", "alerts", "sensitivity", "punishable", "autoPunish", "hitCancelMs", "vlWeight",
            "punishAfter", "punishReason");

    /** A check as the GUI sees it. */
    record CheckInfo(String name, String category) {
    }

    /** What is at a path (first the server file, then the jar). */
    enum Kind { SECTION, BOOLEAN, NUMBER, LIST, STRING, NONE }

    private final PrismaFabric mod;
    private final Yaml yaml;
    private MappingNode root;
    private MappingNode defaults;
    private MappingNode italian;
    private boolean crlf;
    private List<CheckInfo> checks = Collections.emptyList();
    /** the anti-ESP is reloaded only if it changed */
    private boolean antiEspDirty;

    GuiConfig(PrismaFabric mod) {
        this.mod = mod;
        LoaderOptions loader = new LoaderOptions();
        loader.setProcessComments(true);
        DumperOptions dumper = new DumperOptions();
        dumper.setProcessComments(true);
        dumper.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        dumper.setIndent(2);
        dumper.setWidth(4096);
        dumper.setSplitLines(false);
        dumper.setIndicatorIndent(2); // list items indented under their key, as in the shipped file
        dumper.setIndentWithIndicator(true);
        this.yaml = new Yaml(new SafeConstructor(loader), new Representer(dumper), dumper, loader);
    }

    /** Reads the server file again (opening the menu, /prisma reload). */
    void load() {
        defaults = resource("config.yml");
        italian = resource("lang/config-it.yml");
        File file = new File(mod.dataFolder(), "config.yml");
        try {
            String text = Files.readString(file.toPath(), StandardCharsets.UTF_8);
            crlf = text.contains("\r\n");
            Node node = yaml.compose(new java.io.StringReader(text));
            root = node instanceof MappingNode m ? m : emptyMap();
        } catch (Exception unreadable) {
            mod.logger().warning("config.yml unreadable for the menu: " + unreadable);
            root = emptyMap();
        }
        // checks are taken from the code, so new ones show up even if the server file does not have them yet
        List<CheckInfo> list = new ArrayList<>();
        try {
            PlayerData probe = new PlayerData(new java.util.UUID(0L, 1L), "gui-probe");
            Set<String> seen = new LinkedHashSet<>();
            for (Check check : probe.getChecks()) {
                if (seen.add(check.getName())) {
                    list.add(new CheckInfo(check.getName(), check.getCategory()));
                }
            }
        } catch (Throwable error) {
            mod.logger().warning("GUI: cannot list the checks from the code (" + error + ")");
        }
        for (String name : keys(root, "checks")) {
            if (list.stream().noneMatch(c -> c.name().equals(name))) {
                list.add(new CheckInfo(name, "?"));
            }
        }
        checks = list;
    }

    private MappingNode resource(String name) {
        try (InputStream in = GuiConfig.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                return emptyMap();
            }
            Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8);
            Node node = yaml.compose(reader);
            return node instanceof MappingNode m ? m : emptyMap();
        } catch (Exception broken) {
            return emptyMap();
        }
    }

    private static MappingNode emptyMap() {
        return new MappingNode(Tag.MAP, new ArrayList<>(), DumperOptions.FlowStyle.BLOCK);
    }

    List<CheckInfo> checks() {
        return checks;
    }

    CheckInfo check(String name) {
        for (CheckInfo info : checks) {
            if (info.name().equals(name)) {
                return info;
            }
        }
        return new CheckInfo(name, "?");
    }

    // ------------------------------------------------------------------
    // the node tree
    // ------------------------------------------------------------------

    private static NodeTuple tuple(MappingNode map, String key) {
        for (NodeTuple t : map.getValue()) {
            if (t.getKeyNode() instanceof ScalarNode k && k.getValue().equals(key)) {
                return t;
            }
        }
        return null;
    }

    private static NodeTuple tupleAt(MappingNode from, String path) {
        String[] parts = path.split("\\.");
        MappingNode map = from;
        NodeTuple t = null;
        for (int i = 0; i < parts.length; i++) {
            if (map == null) {
                return null;
            }
            t = tuple(map, parts[i]);
            if (t == null) {
                return null;
            }
            map = i < parts.length - 1 && t.getValueNode() instanceof MappingNode m ? m : null;
        }
        return t;
    }

    private static Node nodeAt(MappingNode from, String path) {
        NodeTuple t = tupleAt(from, path);
        return t == null ? null : t.getValueNode();
    }

    private static List<String> keys(MappingNode from, String path) {
        List<String> out = new ArrayList<>();
        if (nodeAt(from, path) instanceof MappingNode m) {
            for (NodeTuple t : m.getValue()) {
                if (t.getKeyNode() instanceof ScalarNode k) {
                    out.add(k.getValue());
                }
            }
        }
        return out;
    }

    boolean isSet(String path) {
        Node node = nodeAt(root, path);
        return node != null && !(node instanceof ScalarNode s && s.getTag().equals(Tag.NULL));
    }

    /** Falls back to the jar only where the mod does the same (never for the punishment ladder). */
    private Node source(String path) {
        Node own = nodeAt(root, path);
        if (own != null) {
            return own;
        }
        return path.startsWith("punish.ladder.") ? null : nodeAt(defaults, path);
    }

    private static Double number(Node node) {
        if (node instanceof ScalarNode s) {
            if (s.getTag().equals(Tag.BOOL)) {
                return Boolean.parseBoolean(s.getValue()) ? 1.0 : 0.0;
            }
            try {
                return Double.parseDouble(s.getValue());
            } catch (NumberFormatException notNumber) {
                return null;
            }
        }
        return null;
    }

    double getDouble(String path, double fallback) {
        Double value = number(source(path));
        return value == null ? fallback : value;
    }

    boolean getBoolean(String path, boolean fallback) {
        Node node = source(path);
        if (node instanceof ScalarNode s) {
            String v = s.getValue().trim().toLowerCase(Locale.ROOT);
            if (v.equals("true") || v.equals("yes") || v.equals("on")) {
                return true;
            }
            if (v.equals("false") || v.equals("no") || v.equals("off")) {
                return false;
            }
        }
        return fallback;
    }

    String getString(String path, String fallback) {
        Node node = source(path);
        return node instanceof ScalarNode s && !s.getTag().equals(Tag.NULL) ? s.getValue() : fallback;
    }

    List<String> getStringList(String path) {
        List<String> out = new ArrayList<>();
        if (source(path) instanceof SequenceNode seq) {
            for (Node item : seq.getValue()) {
                if (item instanceof ScalarNode s) {
                    out.add(s.getValue());
                }
            }
        }
        return out;
    }

    Double factoryValue(String path) {
        return number(nodeAt(defaults, path));
    }

    boolean isInteger(String path) {
        Node node = source(path);
        return node instanceof ScalarNode s && s.getTag().equals(Tag.INT);
    }

    Kind kind(String path) {
        Node node = source(path);
        if (node == null) {
            return Kind.NONE;
        }
        if (node instanceof MappingNode) {
            return Kind.SECTION;
        }
        if (node instanceof SequenceNode) {
            return Kind.LIST;
        }
        Tag tag = node.getTag();
        if (tag.equals(Tag.BOOL)) {
            return Kind.BOOLEAN;
        }
        if (tag.equals(Tag.INT) || tag.equals(Tag.FLOAT)) {
            return Kind.NUMBER;
        }
        return tag.equals(Tag.STR) ? Kind.STRING : Kind.NONE;
    }

    /** All direct keys of a section: first in the jar order, then the server-only ones. */
    List<String> keys(String sectionPath) {
        LinkedHashSet<String> all = new LinkedHashSet<>(keys(defaults, sectionPath));
        all.addAll(keys(root, sectionPath));
        return new ArrayList<>(all);
    }

    boolean isToggle(String key) {
        return TOGGLES.contains(key) || (key.length() > 5 && key.startsWith("check") && Character.isUpperCase(key.charAt(5)));
    }

    boolean isManaged(String key) {
        return MANAGED.contains(key);
    }

    /** The numeric keys of a section: first the default ones (jar order), then the server-only ones. */
    List<String> numericKeys(String sectionPath) {
        Map<String, Boolean> out = new LinkedHashMap<>();
        for (MappingNode from : List.of(defaults, root)) {
            if (nodeAt(from, sectionPath) instanceof MappingNode m) {
                for (NodeTuple t : m.getValue()) {
                    Tag tag = t.getValueNode().getTag();
                    if (t.getKeyNode() instanceof ScalarNode k && (tag.equals(Tag.INT) || tag.equals(Tag.FLOAT))) {
                        out.put(k.getValue(), Boolean.TRUE);
                    }
                }
            }
        }
        return new ArrayList<>(out.keySet());
    }

    // ------------------------------------------------------------------
    // comments (the explanations)
    // ------------------------------------------------------------------

    /** Where the explanations come from, in the menu language. */
    private List<MappingNode> commentSources() {
        return Lang.english() ? List.of(defaults, root) : List.of(italian, root, defaults);
    }

    /** The comment lines above a key, without the hash sign, from the first source that has them. */
    List<String> comments(String path) {
        for (MappingNode source : commentSources()) {
            NodeTuple t = tupleAt(source, path);
            if (t != null) {
                List<String> lines = clean(t.getKeyNode().getBlockComments());
                if (!lines.isEmpty()) {
                    return lines;
                }
            }
        }
        return Collections.emptyList();
    }

    private List<String> inline(String path) {
        for (MappingNode source : commentSources()) {
            NodeTuple t = tupleAt(source, path);
            if (t != null) {
                List<String> lines = clean(t.getValueNode().getInLineComments());
                if (lines.isEmpty()) {
                    lines = clean(t.getKeyNode().getInLineComments());
                }
                if (!lines.isEmpty()) {
                    return lines;
                }
            }
        }
        return Collections.emptyList();
    }

    private static List<String> clean(List<CommentLine> raw) {
        List<String> lines = new ArrayList<>();
        if (raw == null) {
            return lines;
        }
        for (CommentLine line : raw) {
            String text = line.getCommentType() == CommentType.BLANK_LINE || line.getValue() == null ? ""
                    : line.getValue().replace("\t", "  ");
            if (text.startsWith(" ")) {
                text = text.substring(1);
            }
            if (!text.isBlank() && text.trim().chars().allMatch(c -> c == '-' || c == '=')) {
                continue; // separator lines
            }
            lines.add(text);
        }
        while (!lines.isEmpty() && lines.get(0).isBlank()) {
            lines.remove(0);
        }
        while (!lines.isEmpty() && lines.get(lines.size() - 1).isBlank()) {
            lines.remove(lines.size() - 1);
        }
        return lines;
    }

    /** The lines of a section's comments that talk about this key: where the config explains each number. */
    List<String> keyHelp(String sectionPath, String key) {
        List<String> result = new ArrayList<>(comments(sectionPath + "." + key));
        for (String line : inline(sectionPath + "." + key)) {
            result.add(line.trim());
        }
        if (!result.isEmpty()) {
            return result;
        }
        String needle = key.toLowerCase(Locale.ROOT);
        int keyIndent = -1;
        for (String line : comments(sectionPath)) {
            String trimmed = line.trim();
            int indent = line.length() - line.stripLeading().length();
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (keyIndent < 0 && (lower.startsWith(needle + " ") || lower.startsWith(needle + ":"))) {
                String rest = trimmed.substring(key.length()).replaceFirst("^[:\\s]+", "");
                if (!rest.isEmpty()) {
                    result.add(rest);
                }
                keyIndent = indent;
            } else if (keyIndent >= 0 && !trimmed.isEmpty() && indent > keyIndent && result.size() < 6) {
                result.add(trimmed);
            } else if (keyIndent >= 0) {
                break;
            }
        }
        return result;
    }

    // ------------------------------------------------------------------
    // writing
    // ------------------------------------------------------------------

    /** Writes a number respecting the file's type (an integer stays an integer). */
    void setNumber(String path, double value) {
        if (isInteger(path)) {
            set(path, Math.round(value));
        } else {
            set(path, BigDecimal.valueOf(value).setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().doubleValue());
        }
    }

    /** Who is changing the settings now (a menu click or a chat answer), for the staff log; null = the mod. */
    private ServerPlayer actor;

    /** Main thread: the changes until {@code actor(null)} are this staff member's. */
    void actor(ServerPlayer player) {
        this.actor = player;
    }

    /** Sets a value (Boolean, Number, String, List of strings); null removes the key. */
    void set(String path, Object value) {
        ServerPlayer who = actor;
        String before = who == null ? null : describe(nodeAt(root, path));
        write(path, value);
        if (who != null) {
            String after = describe(nodeAt(root, path));
            if (!java.util.Objects.equals(before, after)) {
                StaffAudit.log(who.getGameProfile().name(), who.getUUID(), StaffAudit.CONFIG, "-",
                        path + ": " + StaffAudit.shown(path, before) + " -> " + StaffAudit.shown(path, after));
            }
        }
    }

    /** A value as text for the staff log (null = missing). */
    private static String describe(Node node) {
        if (node instanceof ScalarNode s) {
            return s.getValue();
        }
        if (node instanceof SequenceNode seq) {
            List<String> items = new ArrayList<>();
            for (Node item : seq.getValue()) {
                items.add(item instanceof ScalarNode s ? s.getValue() : "...");
            }
            return items.toString();
        }
        return node == null ? null : "{...}";
    }

    private void write(String path, Object value) {
        if (path.startsWith("antiEsp")) {
            antiEspDirty = true;
        }
        String[] parts = path.split("\\.");
        MappingNode map = root;
        for (int i = 0; i < parts.length - 1; i++) {
            NodeTuple t = tuple(map, parts[i]);
            if (t != null && t.getValueNode() instanceof MappingNode m) {
                map = m;
                continue;
            }
            if (value == null) {
                return; // nothing to remove
            }
            MappingNode child = emptyMap();
            replace(map, parts[i], t, child);
            map = child;
        }
        String key = parts[parts.length - 1];
        NodeTuple t = tuple(map, key);
        if (value == null) {
            if (t != null) {
                map.getValue().remove(t);
            }
            return;
        }
        Node node = toNode(value);
        if (t != null) {
            node.setInLineComments(t.getValueNode().getInLineComments());
        }
        replace(map, key, t, node);
    }

    private static void replace(MappingNode map, String key, NodeTuple old, Node value) {
        if (old != null) {
            int index = map.getValue().indexOf(old);
            map.getValue().set(index, new NodeTuple(old.getKeyNode(), value));
        } else {
            map.getValue().add(new NodeTuple(scalar(Tag.STR, key, DumperOptions.ScalarStyle.PLAIN), value));
        }
    }

    private static ScalarNode scalar(Tag tag, String text, DumperOptions.ScalarStyle style) {
        return new ScalarNode(tag, text, null, null, style);
    }

    private static Node toNode(Object value) {
        if (value instanceof Boolean b) {
            return scalar(Tag.BOOL, b.toString(), DumperOptions.ScalarStyle.PLAIN);
        }
        if (value instanceof Integer || value instanceof Long) {
            return scalar(Tag.INT, value.toString(), DumperOptions.ScalarStyle.PLAIN);
        }
        if (value instanceof Number n) {
            String text = BigDecimal.valueOf(n.doubleValue()).toPlainString();
            if (!text.contains(".")) {
                text += ".0";
            }
            return scalar(Tag.FLOAT, text, DumperOptions.ScalarStyle.PLAIN);
        }
        if (value instanceof List<?> list) {
            List<Node> items = new ArrayList<>();
            for (Object item : list) {
                items.add(scalar(Tag.STR, String.valueOf(item), DumperOptions.ScalarStyle.PLAIN));
            }
            return new SequenceNode(Tag.SEQ, items, DumperOptions.FlowStyle.BLOCK);
        }
        return scalar(Tag.STR, String.valueOf(value), DumperOptions.ScalarStyle.DOUBLE_QUOTED);
    }

    /** Resets a whole section (or a key) to the default values. */
    void resetToFactory(String path) {
        Node factory = nodeAt(defaults, path);
        if (factory instanceof MappingNode m) {
            for (NodeTuple t : m.getValue()) {
                if (t.getKeyNode() instanceof ScalarNode k) {
                    resetToFactory(path + "." + k.getValue());
                }
            }
            for (String key : keys(root, path)) {
                if (tuple(m, key) == null && isManaged(key)) {
                    set(path + "." + key, null);
                }
            }
        } else if (factory instanceof SequenceNode) {
            set(path, getFactoryList(path));
        } else if (factory instanceof ScalarNode s) {
            set(path, plain(s));
        } else {
            set(path, null);
        }
    }

    private List<String> getFactoryList(String path) {
        List<String> out = new ArrayList<>();
        if (nodeAt(defaults, path) instanceof SequenceNode seq) {
            for (Node item : seq.getValue()) {
                if (item instanceof ScalarNode s) {
                    out.add(s.getValue());
                }
            }
        }
        return out;
    }

    private static Object plain(ScalarNode s) {
        Tag tag = s.getTag();
        if (tag.equals(Tag.BOOL)) {
            return Boolean.parseBoolean(s.getValue());
        }
        if (tag.equals(Tag.INT)) {
            try {
                return Long.parseLong(s.getValue());
            } catch (NumberFormatException big) {
                return s.getValue();
            }
        }
        if (tag.equals(Tag.FLOAT)) {
            return Double.parseDouble(s.getValue());
        }
        return s.getValue();
    }

    /** Saves the file and applies it at once (like /prisma reload, the anti-ESP only if it changed). */
    void saveAndApply() {
        StringWriter out = new StringWriter();
        yaml.serialize(root, out);
        String text = out.toString();
        if (crlf) {
            text = text.replace("\r\n", "\n").replace("\n", "\r\n");
        }
        Path target = new File(mod.dataFolder(), "config.yml").toPath();
        try {
            // first a separate file, then the swap: a crash halfway does not leave a truncated config.yml
            Path tmp = target.resolveSibling("config.yml.tmp");
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException noAtomicMove) {
                Files.writeString(target, text, StandardCharsets.UTF_8);
                Files.deleteIfExists(tmp);
            }
        } catch (IOException error) {
            mod.logger().warning("Could not save config.yml: " + error.getMessage());
            return;
        }
        boolean antiEsp = antiEspDirty;
        antiEspDirty = false;
        mod.applyConfig(antiEsp);
    }

    /** A step that fits the value: 4 -> 0.5, 0.05 -> 0.005, 120 -> 50; integers at least 1. */
    static double niceStep(double value, boolean integer) {
        double magnitude = Math.abs(value);
        double step;
        if (magnitude < 1e-9) {
            step = integer ? 1.0 : 0.01;
        } else {
            step = Math.pow(10, Math.floor(Math.log10(magnitude))) / 2.0;
        }
        if (integer) {
            step = Math.max(1.0, Math.round(step));
        }
        return step;
    }
}
