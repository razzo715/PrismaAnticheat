package dev.prisma.ac.modcheck;

import com.github.retrooper.packetevents.protocol.nbt.NBTByte;
import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.protocol.nbt.NBTList;
import com.github.retrooper.packetevents.protocol.nbt.NBTString;
import com.github.retrooper.packetevents.protocol.nbt.NBTType;

import java.util.ArrayList;
import java.util.List;

/**
 * v10: the modcheck trap sign (pure logic, no server).
 *
 * <h3>The trick</h3>
 * A Minecraft text can contain a "translation key" instead of the
 * text: the client replaces it with the phrase in its own language, looking it
 * up also in the files of the installed mods. When the client opens the editor
 * of a sign it turns the formatted text into plain text (resolving the
 * keys) and on closing sends it back to the server. So: a sign with the
 * key of a cheat, editor opened and closed immediately, and we read what comes back.
 * <pre>
 *   key: key.meteor-client.open-gui   fallback: prisma-x7Q2aB
 *     client without Meteor  ->  "prisma-x7Q2aB"   (unknown key: uses the fallback)
 *     client with Meteor     ->  "Open GUI"        (its translation)
 *     blocking client        ->  "key.meteor-client.open-gui"
 * </pre>
 * The last case is never vanilla: with a fallback, a normal client NEVER
 * returns the raw key. Anti-detection mods do it (and the
 * versions of Meteor that protect themselves): it is not proof of a cheat, but
 * the staff wants to know.
 *
 * <h3>0.12.1: nine keys per sign, protections</h3>
 * With more than three keys each line carries up to three, separated by
 * {@link #SEPARATOR} ({@code "%s\u2016%s\u2016%s"}): nine keys per sign
 * instead of three, so fewer signs at every join. With three keys or fewer
 * the sign is identical to before. A key written {@code Name=notice:key}
 * ({@code avviso:} in older builds) is a protection (OpSec): found means a notice, not "cheat client".
 *
 * The cheat key sits inside a "%s" (format with an argument): some
 * protections look only at the outer text and let the
 * argument slip through. The fourth line is a vanilla control ({@code key.jump}):
 * if not even that one gets translated, the client blocks all translations.
 *
 * <h3>0.12: keybinds ({@code keybind:})</h3>
 * A line can also be a "keybind" component: the client resolves it by
 * looking up the KEY registered under that name (KeyMapping), not the language
 * file. A mod that registers the key gives itself away even if it removed its
 * translations: the name of the assigned key comes back ("Right Shift", "Not bound").
 * <pre>
 *   keybind: key.meteor-client.open-gui
 *     client without Meteor  ->  "key.meteor-client.open-gui"   (unknown key)
 *     client with Meteor     ->  "Right Shift"
 * </pre>
 * Here the raw key is the vanilla answer (a keybind has no fallback),
 * so it counts as "nothing", not "blocked".
 *
 * <h3>0.12: versions</h3>
 * Verified on the bytecode of the 1.21.1, 26.1.2 and 26.2 clients: the editor
 * still maps the lines with Component.getString and sends them back on closing,
 * and the translation still searches all namespaces (mods included). The old
 * note "Mojang closed it in 26.1" was wrong and made ALL 26.x clients get
 * skipped. Wurst since 7.41.1 and some mods work around it: if the
 * check finds nothing, it does not mean the client is clean.
 */
public final class SignProbe {

    public static final String CONTROL_KEY = "key.jump";
    /** Start of every fallback text: a response that contains it is vanilla. */
    public static final String TOKEN_PREFIX = "prisma-";

    /** Config prefix for "keybind" lines instead of "translation" lines. */
    public static final String KEYBIND_PREFIX = "keybind:";
    /** 0.12.1: config prefix for the protections (OpSec): found = notice, not cheat. */
    public static final String NOTICE_PREFIX = "notice:";
    /** The same prefix in the config of older builds. */
    public static final String OLD_NOTICE_PREFIX = "avviso:";
    /** 0.12.1: keys per sign (three lines of three) and per line. */
    public static final int MAX_KEYS = 9;
    private static final int PER_LINE = 3;
    /** 0.12.1: between the keys of a line (a character that no translation uses). */
    public static final String SEPARATOR = "\u2016";

    /** A key to try and the client it belongs to. */
    public static final class Key {
        public final String client;
        public final String key;
        /** 0.12: keybind component (registered key) instead of translate */
        public final boolean keybind;
        /** 0.12.1: protection (OpSec): found = notice, not a cheat client */
        public final boolean notice;

        public Key(String client, String key) {
            this(client, key, false);
        }

        public Key(String client, String key, boolean keybind) {
            this(client, key, keybind, false);
        }

        public Key(String client, String key, boolean keybind, boolean notice) {
            this.client = client;
            this.key = key;
            this.keybind = keybind;
            this.notice = notice;
        }

        /**
         * "Name=key", "Name=keybind:key" or (0.12.1) "Name=notice:key" ("avviso:" in older builds)
         * as in the config; null if the line is not valid.
         */
        public static Key parse(String line) {
            if (line == null) {
                return null;
            }
            int eq = line.indexOf('=');
            String client = eq > 0 ? line.substring(0, eq).trim() : "?";
            String key = (eq > 0 ? line.substring(eq + 1) : line).trim();
            boolean notice = key.regionMatches(true, 0, NOTICE_PREFIX, 0, NOTICE_PREFIX.length());
            boolean oldNotice = !notice && key.regionMatches(true, 0, OLD_NOTICE_PREFIX, 0, OLD_NOTICE_PREFIX.length());
            if (notice || oldNotice) {
                key = key.substring((notice ? NOTICE_PREFIX : OLD_NOTICE_PREFIX).length()).trim();
                notice = true;
            }
            boolean keybind = key.regionMatches(true, 0, KEYBIND_PREFIX, 0, KEYBIND_PREFIX.length());
            if (keybind) {
                key = key.substring(KEYBIND_PREFIX.length()).trim();
            }
            if (key.isEmpty() || key.length() > 200) {
                return null;
            }
            return new Key(client.isEmpty() ? "?" : client, key, keybind, notice);
        }
    }

    /** Outcome of a probe. */
    public static final class Result {
        /** clients found, with the translation that gave them away */
        public final List<String> detected = new ArrayList<>();
        /** 0.12.1: protections found ("notice:" keys): they are not cheats */
        public final List<String> notices = new ArrayList<>();
        /** at least one key came back raw: translations blocked */
        public boolean blocked;
        /** all lines empty: the sign did not load, null outcome */
        public boolean empty;
        /**
         * 0.12: the client sent the JSON back as it was: it read the
         * lines as plain text (wrong sign format for its
         * version, missing ViaVersion conversion). Null outcome:
         * previously EVERYONE got "traduzioni bloccate" (translations blocked).
         */
        public boolean formatError;
        /**
         * 0.12: a line without the marker of THIS probe: the client
         * sent back a saved text instead of the sign's one (the AutoSign
         * of Meteor and Wurst rewrites every sign that gets opened, ours
         * included) or a made-up packet. Never vanilla, but it does not say
         * which client: notice, not proof.
         */
        public boolean incoherent;
    }

    private final Key[] keys;
    private final String fallback;
    /** 0.12: text appended at the end of every line (null = none). */
    private final String nonce;

    /**
     * @param keys     from 1 to {@link #MAX_KEYS} keys
     * @param fallback fallback text, different for every probe
     */
    public SignProbe(List<Key> keys, String fallback) {
        this(keys, fallback, null);
    }

    /**
     * @param nonce 0.12: marker different for every probe, appended at the
     *              end of all four lines as plain text. The
     *              client sends it back as is: a response without it is a
     *              recycled text (AutoSign).
     */
    public SignProbe(List<Key> keys, String fallback, String nonce) {
        if (keys.isEmpty() || keys.size() > MAX_KEYS) {
            throw new IllegalArgumentException(dev.prisma.ac.gui.Lang.t("da 1 a ", "from 1 to ") + MAX_KEYS + dev.prisma.ac.gui.Lang.t(" chiavi per cartello", " keys per sign"));
        }
        this.keys = keys.toArray(new Key[0]);
        this.fallback = fallback;
        this.nonce = nonce;
    }

    public String getFallback() {
        return fallback;
    }

    /** 0.12: the names of the clients of this sign, without duplicates ("Meteor Client, Wurst"). */
    public String clientNames() {
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        for (Key k : keys) {
            names.add(k.client);
        }
        return String.join(", ", names);
    }

    // ------------------------------------------------------------ the sign

    /** 0.12.1: the keys of line i (up to three; with three keys or fewer, one per line, as before). */
    private int[] lineRange(int line) {
        int per = Math.max(1, Math.min(PER_LINE, (keys.length + 2) / 3));
        int from = Math.min(keys.length, line * per);
        int to = Math.min(keys.length, from + per);
        return new int[]{from, to};
    }

    /** "%s", or "%s\u2016%s..." with more keys in the line. */
    private static String format(int count) {
        StringBuilder sb = new StringBuilder("%s");
        for (int i = 1; i < count; i++) {
            sb.append(SEPARATOR).append("%s");
        }
        return sb.toString();
    }

    private String jsonArg(Key key) {
        return key.keybind ? "{\"keybind\":" + quote(key.key) + "}"
                : "{\"translate\":" + quote(key.key) + ",\"fallback\":" + quote(fallback) + "}";
    }

    /** The four lines as JSON (server format up to 1.21.4). */
    public String[] jsonLines() {
        String[] out = new String[4];
        for (int i = 0; i < 3; i++) {
            int[] range = lineRange(i);
            if (range[0] >= range[1]) {
                out[i] = "{\"text\":\"\"}";
                continue;
            }
            StringBuilder with = new StringBuilder();
            for (int k = range[0]; k < range[1]; k++) {
                with.append(k > range[0] ? "," : "").append(jsonArg(keys[k]));
            }
            out[i] = "{\"translate\":" + quote(format(range[1] - range[0])) + ",\"with\":[" + with + "]}";
        }
        out[3] = "{\"translate\":" + quote(CONTROL_KEY) + ",\"fallback\":" + quote(fallback) + "}";
        if (nonce != null) {
            for (int i = 0; i < 4; i++) {
                out[i] = out[i].substring(0, out[i].length() - 1) + ",\"extra\":[{\"text\":" + quote(nonce) + "}]}";
            }
        }
        return out;
    }

    /**
     * The sign data.
     *
     * @param componentsAsNbt server 1.21.5+: the text in the block data is
     *                        NBT, no longer JSON inside a string
     */
    public NBTCompound nbt(boolean componentsAsNbt) {
        NBTCompound front = new NBTCompound();
        if (componentsAsNbt) {
            NBTList<NBTCompound> messages = NBTList.createCompoundList();
            for (int i = 0; i < 3; i++) {
                int[] range = lineRange(i);
                messages.addTag(range[0] < range[1] ? nested(range[0], range[1]) : text(""));
            }
            NBTCompound control = new NBTCompound();
            control.setTag("translate", new NBTString(CONTROL_KEY));
            control.setTag("fallback", new NBTString(fallback));
            messages.addTag(control);
            if (nonce != null) {
                for (NBTCompound line : messages.getTags()) {
                    NBTList<NBTCompound> extra = NBTList.createCompoundList();
                    extra.addTag(text(nonce));
                    line.setTag("extra", extra);
                }
            }
            front.setTag("messages", messages);
        } else {
            NBTList<NBTString> messages = NBTList.createStringList();
            for (String line : jsonLines()) {
                messages.addTag(new NBTString(line));
            }
            front.setTag("messages", messages);
        }
        front.setTag("color", new NBTString("black"));
        front.setTag("has_glowing_text", new NBTByte((byte) 0));

        NBTCompound back = new NBTCompound();
        NBTList<NBTString> empty = NBTList.createStringList();
        for (int i = 0; i < 4; i++) {
            empty.addTag(new NBTString(componentsAsNbt ? "" : "{\"text\":\"\"}"));
        }
        back.setTag("messages", empty);
        back.setTag("color", new NBTString("black"));
        back.setTag("has_glowing_text", new NBTByte((byte) 0));

        NBTCompound root = new NBTCompound();
        root.setTag("front_text", front);
        root.setTag("back_text", back);
        root.setTag("is_waxed", new NBTByte((byte) 0));
        return root;
    }

    private NBTCompound nested(int from, int to) {
        NBTList<NBTCompound> with = new NBTList<>(NBTType.COMPOUND);
        for (int k = from; k < to; k++) {
            NBTCompound inner = new NBTCompound();
            if (keys[k].keybind) {
                inner.setTag("keybind", new NBTString(keys[k].key));
            } else {
                inner.setTag("translate", new NBTString(keys[k].key));
                inner.setTag("fallback", new NBTString(fallback));
            }
            with.addTag(inner);
        }
        NBTCompound outer = new NBTCompound();
        outer.setTag("translate", new NBTString(format(to - from)));
        outer.setTag("with", with);
        return outer;
    }

    private static NBTCompound text(String value) {
        NBTCompound c = new NBTCompound();
        c.setTag("text", new NBTString(value));
        return c;
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (char ch : s.toCharArray()) {
            if (ch == '"' || ch == '\\') {
                sb.append('\\').append(ch);
            } else if (ch < 0x20) {
                sb.append(String.format("\\u%04x", (int) ch));
            } else {
                sb.append(ch);
            }
        }
        return sb.append('"').toString();
    }

    // ------------------------------------------------------------ the response

    /** Reads the lines sent back by the client. */
    public Result evaluate(String[] lines) {
        Result r = new Result();
        String[] l = new String[4];
        boolean allEmpty = true;
        for (int i = 0; i < 4; i++) {
            l[i] = lines != null && i < lines.length && lines[i] != null ? lines[i] : "";
            allEmpty &= l[i].isEmpty();
        }
        if (allEmpty) {
            r.empty = true;
            return r;
        }
        // 0.12: JSON sent back as is = the client read the lines
        // as plain text (1.21.5+ client with text in JSON). It says
        // nothing about the mods: null outcome, not "bloccate" (blocked).
        for (String line : l) {
            if (looksLikeRawJson(line)) {
                r.formatError = true;
                return r;
            }
        }
        // 0.12: every line must end with the marker of this probe; then
        // it is stripped and the rest is judged.
        if (nonce != null) {
            for (int i = 0; i < 4; i++) {
                if (!l[i].endsWith(nonce)) {
                    r.incoherent = true;
                    return r;
                }
                l[i] = l[i].substring(0, l[i].length() - nonce.length());
            }
        }
        // The control line must have been translated normally: otherwise the
        // client (or a mod) is manipulating the texts and no line counts as
        // proof, at most as "traduzioni bloccate" (translations blocked).
        String control = l[3];
        boolean controlOk = !(control.isEmpty() || control.equals(CONTROL_KEY)
                || control.contains(TOKEN_PREFIX));
        if (!controlOk) {
            r.blocked = true;
        }
        for (int i = 0; i < 3; i++) {
            int[] range = lineRange(i);
            int count = range[1] - range[0];
            if (count <= 0) {
                continue;
            }
            // 0.12.1: several keys in the line, separated. A different number of pieces
            // = tampered text: no proof, only "bloccate" (blocked).
            String[] parts = count == 1 ? new String[]{l[i]} : l[i].split(SEPARATOR, -1);
            if (parts.length != count) {
                r.blocked = true;
                continue;
            }
            for (int k = 0; k < count; k++) {
                judge(keys[range[0] + k], parts[k], controlOk, r);
            }
        }
        return r;
    }

    /** A key and its response. */
    private static void judge(Key key, String line, boolean controlOk, Result r) {
        if (key.keybind) {
            // keybind: raw = not registered (vanilla, or hidden by a
            // protection: no signal in either case)
            if (line.equals(key.key)) {
                return;
            }
            if (line.isEmpty() || line.equals("%s") || line.contains(TOKEN_PREFIX)) {
                r.blocked = true;
                return;
            }
            if (controlOk) {
                (key.notice ? r.notices : r.detected).add(key.client + " (tasto \"" + shorten(line) + "\")");
            } else {
                r.blocked = true;
            }
            return;
        }
        if (line.contains(TOKEN_PREFIX)) {
            // the fallback (also from a previous probe, or tampered with by a
            // mod): unknown key, like a vanilla client
            return;
        }
        if (line.isEmpty() || line.equals(key.key) || line.equals("%s")) {
            r.blocked = true;
            return;
        }
        if (controlOk) {
            (key.notice ? r.notices : r.detected).add(key.client + " (\"" + shorten(line) + "\")");
        } else {
            r.blocked = true;
        }
    }

    private static boolean looksLikeRawJson(String line) {
        String t = line.trim();
        return t.startsWith("{") && (t.contains("\"translate\"") || t.contains("\"keybind\"")
                || t.contains("\"text\""));
    }

    private static String shorten(String s) {
        String clean = s.replace('§', '&');
        return clean.length() > 40 ? clean.substring(0, 40) + "..." : clean;
    }
}
