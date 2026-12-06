package dev.prisma.ac.api;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.CheckGate;
import dev.prisma.ac.data.PlayerData;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * PrismaAC's API for other plugins (minigames, jump pads, custom
 * enchantments, grappling hooks...): anything that moves a player or makes them hit in
 * ways vanilla does not know.
 *
 * <pre>
 * // plugin.yml:  softdepend: [PrismaAC]
 * if (Bukkit.getPluginManager().isPluginEnabled("PrismaAC")) {
 *     PrismaAPI.exempt(player, "movement", 3000);   // 3 s without movement checks
 *     PrismaAPI.exempt(player, "reach", 500);        // a single check
 *     PrismaAPI.exempt(player, 1000);                // all checks
 * }
 * </pre>
 *
 * A check's name is the one in config.yml ({@code speed}, {@code fly},
 * {@code reach}...); the category one of {@code aim}, {@code combat},
 * {@code movement}, {@code world}, {@code inventory}, {@code packet}
 * (and the others you see in {@code /prisma settings}); {@code *} = all.
 * To cancel a single flag there is {@link PrismaFlagEvent}.
 *
 * All methods can be called from any thread.
 */
public final class PrismaAPI {

    private PrismaAPI() {
    }

    /** true if PrismaAC is loaded and enabled. */
    public static boolean isAvailable() {
        PrismaPlugin plugin = PrismaPlugin.getInstance();
        return plugin != null && plugin.isEnabled();
    }

    /**
     * Exempts the player from a check, a category or from all of them ("*") for
     * {@code millis} milliseconds. If there is already a longer exemption
     * that one stays.
     *
     * @return false if the player is not tracked (not online).
     */
    public static boolean exempt(Player player, String checkOrCategory, long millis) {
        PlayerData data = data(player);
        if (data == null) {
            return false;
        }
        data.getGate().exempt(checkOrCategory, millis, dev.prisma.ac.util.Clock.millis());
        dev.prisma.ac.log.StaffAudit audit = dev.prisma.ac.log.StaffAudit.get();
        if (audit != null && audit.isEnabled()) {
            // the staff log adds them up per plugin (a jump pad asks at every jump)
            dev.prisma.ac.log.StaffAudit.apiExempt(caller(), player.getName(), checkOrCategory, millis);
        }
        return true;
    }

    /** The plugin whose class called the API, cached per class; "PrismaAC" if the call came from inside. */
    private static final ClassValue<String> PLUGIN_OF = new ClassValue<>() {
        @Override
        protected String computeValue(Class<?> type) {
            try {
                return org.bukkit.plugin.java.JavaPlugin.getProvidingPlugin(type).getName();
            } catch (RuntimeException notAPlugin) {
                return "?";
            }
        }
    };

    private static String caller() {
        Class<?> type = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> frames
                .map(StackWalker.StackFrame::getDeclaringClass)
                .filter(c -> !c.getName().startsWith("dev.prisma.ac."))
                .findFirst().orElse(null));
        return type == null ? "PrismaAC" : PLUGIN_OF.get(type);
    }

    /** Exempts from all checks for {@code millis} milliseconds. */
    public static boolean exempt(Player player, long millis) {
        return exempt(player, CheckGate.ALL, millis);
    }

    /** Removes an exemption before it expires ("*" = all). */
    public static void unexempt(Player player, String checkOrCategory) {
        PlayerData data = data(player);
        if (data != null) {
            data.getGate().unexempt(checkOrCategory);
        }
    }

    /**
     * true if at this moment the check is not looking at the player: exemption,
     * world or region without that check.
     */
    public static boolean isExempt(Player player, String check) {
        PlayerData data = data(player);
        if (data == null) {
            return true;
        }
        String name = CheckGate.key(check);
        String category = "";
        for (Check c : data.getChecks()) {
            if (c.getName().equals(name)) {
                category = c.getCategory();
                break;
            }
        }
        return data.getGate().blocks(name, category, dev.prisma.ac.util.Clock.millis());
    }

    /** The player's total VL (the one in the alerts), 0 if not tracked. */
    public static double getViolationLevel(Player player) {
        PlayerData data = data(player);
        return data == null ? 0.0 : data.getTotalVl();
    }

    /** The names of all checks, as in config.yml. */
    public static List<String> getCheckNames() {
        PrismaPlugin plugin = PrismaPlugin.getInstance();
        if (plugin == null || plugin.getStaff() == null) {
            return Collections.emptyList();
        }
        List<String> names = new ArrayList<>();
        plugin.getStaff().getEditor().getChecks().forEach(info -> names.add(info.name()));
        return names;
    }

    private static PlayerData data(Player player) {
        PrismaPlugin plugin = PrismaPlugin.getInstance();
        if (plugin == null || player == null) {
            return null;
        }
        return plugin.getDataManager().get(player.getUniqueId());
    }
}
