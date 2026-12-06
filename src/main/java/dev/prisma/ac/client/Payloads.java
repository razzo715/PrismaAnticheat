package dev.prisma.ac.client;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 0.12.1: reading the client's custom packets (brand and channel registrations). Pure logic, no server.
 *
 * <ul>
 *   <li>{@code minecraft:brand}: a Minecraft string (VarInt length + UTF-8);</li>
 *   <li>{@code minecraft:register} / {@code minecraft:unregister} (and {@code REGISTER} of old clients): the channel
 *       names separated by a zero character;</li>
 *   <li>{@code c:register} (common network of recent mod loaders, Fabric API): version, phase and the channel list,
 *       each as a string. If it cannot be read in that format it is tried as {@code minecraft:register}.</li>
 * </ul>
 * Everything the client writes goes through {@link #clean}: no colors, no control characters,
 * limited length (it ends up in staff messages and in the log).
 */
public final class Payloads {

    /** Maximum number of channels read from one packet: beyond that it is spam (the rest is ignored). */
    public static final int MAX_CHANNELS = 128;
    private static final int MAX_NAME = 100;

    private Payloads() {
    }

    /** The custom packet type, from the channel name. */
    public enum Kind {
        BRAND, REGISTER, UNREGISTER, COMMON_REGISTER, OTHER
    }

    public static Kind kind(String channel) {
        if (channel == null) {
            return Kind.OTHER;
        }
        String c = channel.toLowerCase(Locale.ROOT);
        switch (c) {
            case "minecraft:brand":
            case "mc|brand":
                return Kind.BRAND;
            case "minecraft:register":
            case "register":
                return Kind.REGISTER;
            case "minecraft:unregister":
            case "unregister":
                return Kind.UNREGISTER;
            case "c:register":
                return Kind.COMMON_REGISTER;
            default:
                return Kind.OTHER;
        }
    }

    /** Minecraft string: VarInt length + UTF-8 (some clients send the text without a length). */
    public static String readString(byte[] data) {
        if (data == null) {
            return "";
        }
        int[] at = {0};
        int len = readVarInt(data, at);
        if (len < 0 || at[0] + len > data.length) {
            return new String(data, StandardCharsets.UTF_8).trim();
        }
        return new String(data, at[0], len, StandardCharsets.UTF_8);
    }

    /** The channels of minecraft:register / unregister. */
    public static List<String> splitChannels(byte[] data) {
        if (data == null || data.length == 0) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= data.length && out.size() < MAX_CHANNELS; i++) {
            if (i == data.length || data[i] == 0) {
                if (i > start) {
                    String name = clean(new String(data, start, i - start, StandardCharsets.UTF_8));
                    if (!name.isEmpty()) {
                        out.add(name);
                    }
                }
                start = i + 1;
            }
        }
        return out;
    }

    /**
     * c:register: VarInt version, phase string, VarInt count, then the channels. null if the format does not match
     * (it will be read as minecraft:register).
     */
    public static List<String> commonRegister(byte[] data) {
        if (data == null) {
            return null;
        }
        int[] at = {0};
        int version = readVarInt(data, at);
        if (version < 0 || version > 1000) {
            return null;
        }
        int phaseLen = readVarInt(data, at);
        if (phaseLen < 0 || phaseLen > 64 || at[0] + phaseLen > data.length) {
            return null;
        }
        at[0] += phaseLen;
        int count = readVarInt(data, at);
        if (count < 0 || count > 4096) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int len = readVarInt(data, at);
            if (len < 0 || len > 32767 || at[0] + len > data.length) {
                return null;
            }
            if (out.size() < MAX_CHANNELS) {
                String name = clean(new String(data, at[0], len, StandardCharsets.UTF_8));
                if (!name.isEmpty()) {
                    out.add(name);
                }
            }
            at[0] += len;
        }
        return at[0] == data.length ? out : null;
    }

    /** VarInt from data[at[0]]; -1 if broken. */
    static int readVarInt(byte[] data, int[] at) {
        int value = 0;
        int position = 0;
        while (at[0] < data.length) {
            byte b = data[at[0]++];
            value |= (b & 0x7F) << position;
            if ((b & 0x80) == 0) {
                return value;
            }
            position += 7;
            if (position >= 32) {
                return -1;
            }
        }
        return -1;
    }

    /**
     * What the client writes, cleaned up: no colors (&amp;, \u00A7), no control characters or line
     * breaks, no spaces (they serve as separator in the log), at most 100 characters.
     */
    public static String clean(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(raw.length(), MAX_NAME));
        for (int i = 0; i < raw.length() && out.length() < MAX_NAME; i++) {
            char c = raw.charAt(i);
            if (c == '\u00A7' || c == '&' || Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                    || Character.isSurrogate(c) || Character.isWhitespace(c)) {
                continue;
            }
            out.append(c);
        }
        return out.toString();
    }

    /** The cleaned brand: like {@link #clean} but spaces stay ("Feather Fabric"), at most 64 characters. */
    public static String cleanBrand(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(raw.length(), 64));
        for (int i = 0; i < raw.length() && out.length() < 64; i++) {
            char c = raw.charAt(i);
            if (c == '\u00A7' || c == '&' || Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                    || Character.isSurrogate(c)) {
                continue;
            }
            out.append(c);
        }
        return out.toString().trim();
    }
}
