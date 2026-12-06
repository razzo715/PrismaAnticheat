package dev.prisma.ac.util;

import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * 0.12.1 (security): a player's name inside a command run by the CONSOLE.
 *
 * <p>Minecraft accepts in names any character that isn't a space, a control character or non-ASCII, up to 16
 * (StringUtil.isValidPlayerName). With Mojang authentication names are only letters, digits and "_", and Paper
 * by default checks them offline too (perform-username-validation). But on Spigot in offline mode, or behind
 * an offline proxy, you can also join as "@a": "kick %player% ..." became "kick @a ..." (everyone kicked) and a
 * ban "ban %player%" banned everyone online, with the console's permissions. The same goes for a name starting
 * with "-" (many ban plugins read it as an option, for example "-s").
 *
 * <p>Only a name made of letters, digits and "_" passes here, with at most one "." or "*" prefix in front
 * (Floodgate Bedrock players). Otherwise the command does NOT run and the log says why.
 */
public final class ConsoleCommands {

    private static final Pattern SAFE_NAME = Pattern.compile("[.*]?[A-Za-z0-9_]{1,16}");

    private ConsoleCommands() {
    }

    /** Can the name be put in a console command? */
    public static boolean safeName(String name) {
        return name != null && name.length() <= 17 && SAFE_NAME.matcher(name).matches();
    }

    /**
     * The command with {@code %player%} replaced, or null if the name isn't safe: in that case it writes a
     * warning to the log (with the name made readable) and the caller runs nothing.
     *
     * @param what what was being done, for the log ("scala di punizioni", "banwave"...)
     */
    public static String withPlayer(String command, String name, Logger log, String what) {
        if (command == null) {
            return null;
        }
        if (!command.contains("%player%")) {
            return command;
        }
        if (!safeName(name)) {
            if (log != null) {
                log.warning(dev.prisma.ac.gui.Lang.t("[sicurezza] ", "[security] ") + what + dev.prisma.ac.gui.Lang.t(": comando NON eseguito per il giocatore \"", ": command NOT run for player \"") + printable(name)
                        + dev.prisma.ac.gui.Lang.t("\": il nome ha caratteri che in un comando della console sono pericolosi (per esempio @a", "\": the name has characters that are dangerous in a console command (for example @a")
                        + dev.prisma.ac.gui.Lang.t(" vuol dire tutti i giocatori). Server offline o senza controllo dei nomi?", " means all players). Offline server or no name verification?"));
            }
            return null;
        }
        return command.replace("%player%", name);
    }

    /** The name as it is, but with invisible or odd characters shown as \\uXXXX. */
    public static String printable(String name) {
        if (name == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder(name.length() + 8);
        for (int i = 0; i < name.length() && i < 32; i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
