package dev.prisma.ac.staff;

import dev.prisma.ac.log.StaffAudit;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.UUID;

/** Bukkit side of the staff log ({@link StaffAudit}): who acted, from a command sender or a staff name. */
public final class Audit {

    private Audit() {
    }

    /** An action by whoever ran a command (a player or the console). */
    public static void log(CommandSender sender, String action, String target, String detail) {
        StaffAudit.log(sender.getName(), sender instanceof Player player ? player.getUniqueId() : null, action, target,
                detail);
    }

    /** An action by a staff member known by name (the UUID if they are online). Main thread. */
    public static void log(String staff, String action, String target, String detail) {
        Player online = staff == null ? null : Bukkit.getPlayerExact(staff);
        StaffAudit.log(staff == null ? "?" : staff, online == null ? null : online.getUniqueId(), action, target, detail);
    }

    /** An action by a staff member known by UUID (null = the console). Main thread. */
    public static void log(UUID staff, String action, String target, String detail) {
        Player online = staff == null ? null : Bukkit.getPlayer(staff);
        String name = staff == null ? "CONSOLE" : online != null ? online.getName() : staff.toString();
        StaffAudit.log(name, staff, action, target, detail);
    }
}
