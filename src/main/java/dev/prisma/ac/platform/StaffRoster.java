package dev.prisma.ac.platform;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * PrismaAC staff without operator status: an operator appoints a player (/prisma staff add), who then has the
 * staff permissions (prisma.admin: alerts, menus, staff commands) without the server's operator powers. Never
 * the bypass. Kept in staff.txt in the data folder, one line per staffer: uuid, name, who appointed them, date.
 */
public final class StaffRoster {

    /** One appointed staffer. */
    public record Member(UUID uuid, String name, String by, String since) {
    }

    private final File file;
    private final Logger logger;
    private final Map<UUID, Member> members = new LinkedHashMap<>();

    public StaffRoster(File folder, Logger logger) {
        this.file = new File(folder, "staff.txt");
        this.logger = logger;
    }

    public synchronized void load() {
        members.clear();
        if (!file.isFile()) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                String[] parts = trimmed.split("\\s+");
                try {
                    UUID uuid = UUID.fromString(parts[0]);
                    members.put(uuid, new Member(uuid, parts.length > 1 ? parts[1] : "?",
                            parts.length > 2 ? parts[2] : "?", parts.length > 3 ? parts[3] : "?"));
                } catch (IllegalArgumentException badLine) {
                    logger.warning("staff.txt: line ignored: " + trimmed);
                }
            }
        } catch (IOException error) {
            logger.warning("Cannot read staff.txt: " + error.getMessage());
        }
    }

    private void save() {
        List<String> lines = new ArrayList<>();
        lines.add("# PrismaAC staff appointed by an operator (/prisma staff add|remove|list).");
        lines.add("# uuid name appointed-by date");
        for (Member m : members.values()) {
            lines.add(m.uuid() + " " + m.name() + " " + m.by() + " " + m.since());
        }
        try {
            Files.write(file.toPath(), lines, StandardCharsets.UTF_8);
        } catch (IOException error) {
            logger.warning("Cannot write staff.txt: " + error.getMessage());
        }
    }

    public synchronized boolean contains(UUID uuid) {
        return members.containsKey(uuid);
    }

    /** @return false if already staff */
    public synchronized boolean add(UUID uuid, String name, String by) {
        if (members.containsKey(uuid)) {
            return false;
        }
        members.put(uuid, new Member(uuid, name, by.replaceAll("\\s+", "_"), LocalDate.now().toString()));
        save();
        return true;
    }

    /** Removes by uuid or, for offline players, by name. @return the removed member, null if none */
    public synchronized Member remove(UUID uuid, String name) {
        Member removed = uuid == null ? null : members.remove(uuid);
        if (removed == null && name != null) {
            for (Member m : new ArrayList<>(members.values())) {
                if (m.name().equalsIgnoreCase(name)) {
                    removed = members.remove(m.uuid());
                    break;
                }
            }
        }
        if (removed != null) {
            save();
        }
        return removed;
    }

    public synchronized List<Member> list() {
        return new ArrayList<>(members.values());
    }

    /** The stored name follows the player's current one. */
    public synchronized void rename(UUID uuid, String name) {
        Member m = members.get(uuid);
        if (m != null && !m.name().equals(name)) {
            members.put(uuid, new Member(uuid, name, m.by(), m.since()));
            save();
        }
    }
}
