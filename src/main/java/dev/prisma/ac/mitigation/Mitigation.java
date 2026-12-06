package dev.prisma.ac.mitigation;

import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.platform.ConfigView;
import dev.prisma.ac.platform.Platform;
import dev.prisma.ac.platform.PlayerHandle;

import java.util.Locale;
import java.util.function.BiConsumer;

/**
 * 0.12.1: the correction when a check flags: remove the advantage immediately, before (and sometimes instead of)
 * the punishment. Every flag passes through here ({@code Check.fail}); the correction depends on the check type.
 *
 * <table>
 *   <tr><th>check</th><th>correction</th></tr>
 *   <tr><td>movement, badpackets, blink</td><td>sent back to the last safe position (setback)</td></tr>
 *   <tr><td>boatfly, mountspeed, nosaddle</td><td>dismounted from the vehicle</td></tr>
 *   <tr><td>nofall</td><td>the fall damage the client hid is applied by the server (NoFallCheck)</td></tr>
 *   <tr><td>world and scaffold (scaffold, godbridge, baritone, nuker, breaking, airplace)</td><td>placements and
 *       breaks cancelled for a few seconds</td></tr>
 *   <tr><td>combat and aim, fakelag, pingspoof</td><td>hits cancelled for a while</td></tr>
 *   <tr><td>inventory (inventory, autoarmor) and autototem</td><td>inventory closed, clicks and hand swap
 *       cancelled</td></tr>
 *   <tr><td>fastuse (fast XP, throws, placements every tick)</td><td>item use and placements
 *       cancelled</td></tr>
 *   <tr><td>projectileaim (off by default: {@code mitigate: 0})</td><td>item use (bow, crossbow, trident,
 *       throws) and placements cancelled</td></tr>
 *   <tr><td>autofish (off by default: {@code mitigate: 0})</td><td>item use (the rod) and placements
 *       cancelled</td></tr>
 *   <tr><td>autorespawn, packetlimit (already blocks on its own), modcheck, boatphysics (new, issue
 *       126), horsephysics (new), pigphysics and striderphysics (new), riptidephysics
 *       (new)</td>
 *       <td>none</td></tr>
 *   <tr><td>impossible movement in one packet (simulation, physics, timer)</td><td>immediately, without
 *       waiting for the flag: hits cancelled and setback ({@link #impossibleMove})</td></tr>
 * </table>
 * Everything is turned off with {@code mitigation.enabled: false}, per type in the {@code mitigation} section,
 * or per check with {@code checks.<nome>.mitigate: 0}. In silent mode, no corrections. Never on players with
 * {@code prisma.bypass}.
 */
public final class Mitigation {

    public enum Kind {
        SETBACK, DISMOUNT, FALL, BLOCKS, HITS, INVENTORY, USE, NONE
    }

    /** The general settings (mitigation section of the config). */
    public static final class Config {
        public boolean enabled = true;
        public boolean setback = true;
        public double maxDistance = 30.0;
        public boolean dismount = true;
        public boolean fallDamage = true;
        public long hitCancelMs = 1000L;
        public long placeCancelMs = 2000L;
        public long breakCancelMs = 2000L;
        public long clickCancelMs = 2000L;
        public long useCancelMs = 2000L;
        /** 0.12.1: hits, placements and breaks cancelled after an impossible movement (impossibleMove). */
        public long instantCancelMs = 500L;

        public static Config from(ConfigView s) {
            Config c = new Config();
            if (s == null) {
                return c;
            }
            c.enabled = s.getBoolean("enabled", true);
            c.setback = s.getBoolean("setback", true);
            c.maxDistance = Math.max(1.0, s.getDouble("setbackMaxDistance", 30.0));
            c.dismount = s.getBoolean("dismount", true);
            c.fallDamage = s.getBoolean("fallDamage", true);
            c.hitCancelMs = Math.max(0L, s.getLong("hitCancelMs", 1000L));
            c.placeCancelMs = Math.max(0L, s.getLong("placeCancelMs", 2000L));
            c.breakCancelMs = Math.max(0L, s.getLong("breakCancelMs", 2000L));
            c.clickCancelMs = Math.max(0L, s.getLong("clickCancelMs", 2000L));
            c.useCancelMs = Math.max(0L, s.getLong("useCancelMs", 2000L));
            c.instantCancelMs = Math.max(0L, s.getLong("instantCancelMs", 500L));
            return c;
        }
    }

    /** A check value ({@code checks.<nome>.<chiave>}), or the fallback. */
    @FunctionalInterface
    public interface Setting {
        double get(String key, double fallback);
    }

    private static volatile Config config = new Config();

    /** Bench only: the corrections in place of the server ("setback 64.0", "blocchi 2000"...). */
    public static volatile BiConsumer<PlayerData, String> testHook;

    private Mitigation() {
    }

    public static void load(ConfigView file) {
        config = Config.from(file.section("mitigation"));
    }

    public static Config config() {
        return config;
    }

    /** The correction type of a check. */
    public static Kind kindOf(String category, String name) {
        String n = name.toLowerCase(Locale.ROOT);
        switch (category) {
            case "Movement":
                return switch (n) {
                    case "boatfly", "mountspeed", "nosaddle" -> Kind.DISMOUNT;
                    case "nofall" -> Kind.FALL;
                    // a slowed-down client gains no distance, an automatic save is a vanilla fall: nothing to
                    // take back
                    case "timerdeficit", "clutch" -> Kind.NONE;
                    // new, with no recording of a real boat behind it yet: it only watches (a
                    // dismount like boatfly can come once it is confirmed in game)
                    case "boatphysics" -> Kind.NONE;
                    // new, the same as boatphysics: no recording of a real horse behind it yet
                    case "horsephysics" -> Kind.NONE;
                    // the horse's engine for a pig, the same
                    case "pigphysics" -> Kind.NONE;
                    case "striderphysics" -> Kind.NONE;
                    // new, the Riptide launch in the exact engine, no recording of a real launch behind
                    // it yet: it only watches
                    case "riptidephysics" -> Kind.NONE;
                    default -> Kind.SETBACK;
                };
            case "BadPackets":
                return Kind.SETBACK;
            case "World":
                // edgetiming: the movement is vanilla, nothing to take back (observation only)
                // afkmacro: a macro that keeps the player active, nothing to take back (observation only)
                // autofish: the rod is not used for a while (mitigate: 0 by default)
                return n.equals("edgetiming") || n.equals("afkmacro") ? Kind.NONE
                        : n.equals("autofish") ? Kind.USE : Kind.BLOCKS;
            case "Scaffold":
                return Kind.BLOCKS;
            case "Combat":
                // auto totem puts the totem back with a click or with the hand swap: those are cancelled;
                // projectileaim: the bow, the crossbow, the trident and the throws (mitigate: 0 by default)
                // autoweapon: observation only for now
                return n.equals("autototem") ? Kind.INVENTORY : n.equals("projectileaim") ? Kind.USE
                        : n.equals("autoweapon") ? Kind.NONE : Kind.HITS;
            case "Aim":
                return Kind.HITS;
            case "Inventory":
                return Kind.INVENTORY;
            case "Packet":
                return switch (n) {
                    case "blink" -> Kind.SETBACK;
                    case "fakelag", "pingspoof" -> Kind.HITS;
                    case "fastuse" -> Kind.USE;
                    default -> Kind.NONE;
                };
            default:
                return Kind.NONE;
        }
    }

    /** The correction of a type, in one line (check menu). */
    public static String describe(Kind kind, boolean english) {
        return switch (kind) {
            case SETBACK -> english ? "sent back to the last safe position" : "riportato all'ultima posizione sicura";
            case DISMOUNT -> english ? "made to get off the vehicle" : "fatto scendere dal veicolo";
            case FALL -> english ? "the server applies the hidden fall damage" : "il server applica la caduta nascosta";
            case BLOCKS -> english ? "placing and breaking cancelled for a while" : "piazzamenti e rotture annullati";
            case HITS -> english ? "hits cancelled for a while" : "colpi annullati per un po'";
            case INVENTORY -> english ? "inventory closed, clicks and hand swaps cancelled"
                    : "inventario chiuso, click e scambio di mano annullati";
            case USE -> english ? "item use and placing cancelled for a while" : "uso degli oggetti e piazzamenti annullati";
            default -> english ? "none" : "nessuna";
        };
    }

    /** Is the correction allowed for this check right now (enabled, not silent, not excluded)? */
    public static boolean allowed(Setting setting) {
        if (!config.enabled || setting.get("mitigate", 1.0) < 0.5) {
            return false;
        }
        Platform platform = Platform.get();
        return platform == null || !platform.settings().isSilent();
    }

    /** From Check.fail (any thread): the correction for this flag. */
    public static void apply(String category, String name, PlayerData data, Setting setting) {
        long now = dev.prisma.ac.util.Clock.millis();
        Kind kind = kindOf(category, name);
        if (kind == Kind.SETBACK || kind == Kind.DISMOUNT || kind == Kind.FALL) {
            data.getMitigation().noteMovementFlag(now);
        }
        if (!allowed(setting)) {
            return;
        }
        Config c = config;
        // the check's hitCancelMs, if set: applies to any check (as before)
        long ownHits = (long) setting.get("hitCancelMs", 0.0);
        if (ownHits > 0L) {
            data.blockAttacks(ownHits);
        }
        switch (kind) {
            case SETBACK -> {
                if (setting.get("setback", c.setback ? 1.0 : 0.0) >= 0.5) {
                    setback(data);
                }
            }
            case DISMOUNT -> {
                if (setting.get("setback", c.dismount ? 1.0 : 0.0) >= 0.5) {
                    dismount(data, now);
                }
            }
            case BLOCKS -> {
                // baritone: by default only breaks (it is a bot that digs). Its false flags on honest players in the
                // crystal bench come from obsidian placed in the center of the block: no placements
                // cancelled in PvP. With checks.baritone.placeCancelMs they are turned back on.
                long defPlace = n(name).equals("baritone") ? 0L : c.placeCancelMs;
                long place = (long) setting.get("placeCancelMs", defPlace);
                long brk = (long) setting.get("breakCancelMs", c.breakCancelMs);
                if (place > 0L) {
                    data.getMitigation().blockPlacing(place, now);
                }
                if (brk > 0L) {
                    data.getMitigation().blockBreaking(brk, now);
                }
                hook(data, "blocchi " + place + "/" + brk);
            }
            case HITS -> {
                if (ownHits <= 0L && c.hitCancelMs > 0L) {
                    data.blockAttacks(c.hitCancelMs);
                    hook(data, "colpi " + c.hitCancelMs);
                }
            }
            case INVENTORY -> {
                long clicks = (long) setting.get("clickCancelMs", c.clickCancelMs);
                if (clicks > 0L) {
                    data.getMitigation().blockClicks(clicks, now);
                    closeInventory(data, now);
                }
            }
            case USE -> {
                long use = (long) setting.get("useCancelMs", c.useCancelMs);
                if (use > 0L) {
                    data.getMitigation().blockUse(use, now);
                    data.getMitigation().blockPlacing(use, now); // the fast place
                    hook(data, "uso " + use);
                }
            }
            default -> {
                // FALL: the damage is applied by NoFallCheck on landing; NONE: nothing
            }
        }
    }

    /**
     * 0.12.1: an impossible movement in ONE packet (or in a single client tick): the client teleported
     * itself. It is used for a hit from far away (forward, hit, back: the reach, measured from the new
     * position, looks normal) or to dodge a splash potion exactly in the tick it lands (the server applies
     * the effect to whoever is in range in THAT tick, at the position the client declared). Going there and
     * coming back are two packets: with the buffer of the movement checks (flag above 2) no flag and no setback.
     *
     * Here the correction starts at the FIRST packet; the flag still waits for the buffer (a false one costs a
     * setback, not an alert):
     * <ul>
     *   <li>from {@code instantCancel} blocks of offset (check): hits, placements and breaks cancelled for
     *       {@code mitigation.instantCancelMs}. The hit arrives after the movement on the same network thread,
     *       so it is already cancelled;</li>
     *   <li>from {@code instantSetback} blocks: immediate setback. It runs on the next scheduler cycle, which on
     *       the main thread comes before the entity tick: the potion lands on the player already sent
     *       back.</li>
     * </ul>
     * 0 = off; with no keys in the config, 0.5 and 1.0 apply, or 0 if {@code onByDefault} is false (physics).
     * Network thread.
     */
    public static void impossibleMove(PlayerData data, Setting setting, double offset, String what,
                                      boolean onByDefault) {
        double cancelAt = setting.get("instantCancel", onByDefault ? 0.5 : 0.0);
        double setbackAt = setting.get("instantSetback", onByDefault ? 1.0 : 0.0);
        boolean cancel = cancelAt > 0.0 && offset >= cancelAt;
        boolean back = setbackAt > 0.0 && offset >= setbackAt;
        if (!cancel && !back) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        PlayerMitigation m = data.getMitigation();
        // the position after the jump does not become "safe" (even in silent mode)
        m.noteMovementFlag(now);
        if (!allowed(setting)) {
            return;
        }
        long ms = config.instantCancelMs;
        if (cancel && ms > 0L) {
            data.blockAttacks(ms);
            m.blockPlacing(ms, now);
            m.blockBreaking(ms, now);
        }
        m.instant++;
        String amount = String.format(Locale.ROOT, "%.2f", offset);
        data.debug("&7" + what + dev.prisma.ac.gui.Lang.t(": spostamento impossibile di ", ": impossible movement of ") + amount + dev.prisma.ac.gui.Lang.t(" blocchi", " blocks")
                + (cancel && ms > 0L ? dev.prisma.ac.gui.Lang.t(", colpi annullati ", ", hits cancelled ") + ms + " ms" : "") + (back ? ", setback" : ""));
        hook(data, "istantaneo " + what + " " + amount);
        if (back && config.setback) {
            setback(data);
        }
    }

    /** Sends the player back to the last safe position (on the main thread). At most once every 250 ms. */
    public static void setback(PlayerData data) {
        PlayerMitigation m = data.getMitigation();
        long now = dev.prisma.ac.util.Clock.millis();
        if (now - m.lastSetbackAt < 250L) {
            return;
        }
        double[] spot = m.getSafe();
        if (spot == null) {
            return;
        }
        m.lastSetbackAt = now;
        m.setbacks++;
        if (hook(data, "setback " + spot[1])) {
            return;
        }
        Platform platform = Platform.get();
        if (platform == null || !platform.isRunning()) {
            return;
        }
        double maxSq = config.maxDistance * config.maxDistance;
        platform.runSync(() -> {
            PlayerHandle player = platform.player(data.getUuid());
            if (player == null || !player.isOnline() || player.hasBypass() || player.isDead()) {
                return;
            }
            double[] current = player.location();
            double dx = current[0] - spot[0];
            double dy = current[1] - spot[1];
            double dz = current[2] - spot[2];
            if (dx * dx + dy * dy + dz * dz > maxSq) {
                return; // safe position too old or too far: better not to teleport
            }
            if (player.isInsideVehicle()) {
                player.leaveVehicle();
            }
            player.teleport(spot[0], spot[1], spot[2], (float) current[3], (float) current[4]);
        });
    }

    private static void dismount(PlayerData data, long now) {
        PlayerMitigation m = data.getMitigation();
        if (now - m.lastDismountAt < 1000L) {
            return;
        }
        m.lastDismountAt = now;
        if (hook(data, "scendi dal veicolo")) {
            return;
        }
        Platform platform = Platform.get();
        if (platform == null || !platform.isRunning()) {
            return;
        }
        platform.runSync(() -> {
            PlayerHandle player = platform.player(data.getUuid());
            if (player != null && player.isInsideVehicle() && !player.hasBypass()) {
                player.leaveVehicle();
            }
        });
    }

    private static void closeInventory(PlayerData data, long now) {
        PlayerMitigation m = data.getMitigation();
        if (now - m.lastCloseAt < 1000L) {
            return;
        }
        m.lastCloseAt = now;
        if (hook(data, "inventario chiuso")) {
            return;
        }
        Platform platform = Platform.get();
        if (platform == null || !platform.isRunning()) {
            return;
        }
        platform.runSync(() -> {
            PlayerHandle player = platform.player(data.getUuid());
            if (player != null && !player.hasBypass()) {
                player.closeInventory();
            }
        });
    }

    /**
     * NoFall: the client hid a fall of {@code blocks} blocks. The server puts it back into the player's fall
     * distance: on the next "on ground" packet (which the cheat always sends) it computes the damage itself, with
     * the real feather falling, attributes and landing block.
     */
    public static void fallDamage(PlayerData data, double blocks) {
        if (!config.fallDamage || blocks <= 3.0) {
            return;
        }
        if (hook(data, "caduta " + Math.round(blocks * 10.0) / 10.0)) {
            return;
        }
        Platform platform = Platform.get();
        if (platform == null || !platform.isRunning()) {
            return;
        }
        platform.runSync(() -> {
            PlayerHandle player = platform.player(data.getUuid());
            if (player != null && player.isOnline() && !player.hasBypass()
                    && !player.canFly() && !player.isInsideVehicle()) {
                player.setFallDistance(Math.max(player.fallDistance(), (float) blocks));
            }
        });
    }

    /** Main thread: a cancelled placement or break. */
    public static void countBlockCancelled(PlayerData data) {
        data.getMitigation().countBlockCancelled();
    }

    private static String n(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    private static boolean hook(PlayerData data, String action) {
        BiConsumer<PlayerData, String> h = testHook;
        if (h != null) {
            h.accept(data, action);
            return true;
        }
        return false;
    }
}
