package dev.prisma.ac.staff.test;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Knockback test: the server gives the player a push like that of a
 * hit (horizontal {@code strength}, vertical 0.4) in a direction free
 * of walls, and watches how far they move in the following ticks.
 *
 * <h3>How far a vanilla client moves</h3>
 * The client physics is simulated with no keys pressed: first tick from the
 * ground (ground friction 0.546), then in the air (0.91 horizontally, gravity
 * 0.08 and friction 0.98 vertically), then the slide on landing. With 0.4 of
 * knockback that is about 2 blocks horizontally and 1.1 in height.
 * By pressing the opposite key an honest player removes at most about one
 * block, so they stay above 40-50%. A full antiknockback stays close to 0.
 *
 * The velocity check is also watched, since it sees the same push through
 * transactions: if it flags in the meantime, that is written in the result.
 *
 * It is a tool for staff: the result goes to chat, it does not punish.
 */
final class KnockbackTest extends ActiveTest {

    private static final double VERTICAL = 0.4;

    private final PlayerData data;
    private final double strength;
    private Location start;
    private Vector direction;
    private double expectedHorizontal;
    private double expectedVertical;
    private double maxAlong;
    private double maxRise;
    private int ticks;
    private int limitTicks;
    private double velocityFlagsBefore;

    KnockbackTest(PrismaPlugin plugin, Player target, PlayerData data, UUID staff, boolean automatic, double strength) {
        super(plugin, target, staff, automatic);
        this.data = data;
        this.strength = strength;
    }

    @Override
    String name() {
        return "knockback";
    }

    /** Checks that the test can be run and gives the push. @return null if started, otherwise the reason. */
    String launch() {
        GameMode mode = target.getGameMode();
        if (mode == GameMode.CREATIVE || mode == GameMode.SPECTATOR) {
            return dev.prisma.ac.gui.Lang.t("e' in ", "is in ") + mode.name().toLowerCase();
        }
        if (target.isFlying() || target.isGliding() || target.isInsideVehicle() || target.isSwimming()
                || target.isDead()) {
            return dev.prisma.ac.gui.Lang.t("sta volando, planando, nuotando o e' su un veicolo", "is flying, gliding, swimming or in a vehicle");
        }
        Location location = target.getLocation();
        Block below = location.clone().subtract(0.0, 0.2, 0.0).getBlock();
        if (!below.getType().isSolid()) {
            return dev.prisma.ac.gui.Lang.t("non e' appoggiato a terra", "is not standing on the ground");
        }
        if (!safeFloor(below)) {
            return dev.prisma.ac.gui.Lang.t("e' su un blocco che cambia il movimento (", "is on a block that changes movement (") + below.getType().name().toLowerCase() + ")";
        }
        Vector free = freeDirection(location);
        if (free == null) {
            return dev.prisma.ac.gui.Lang.t("non ha intorno 3 blocchi liberi con il pavimento pieno e sicuro", "does not have 3 free blocks around with a full, safe floor")
                    + dev.prisma.ac.gui.Lang.t(" (muri, soffitto, ragnatele, acqua, lava o un bordo): spostalo in campo aperto", " (walls, ceiling, cobwebs, water, lava or an edge): move them to open ground");
        }
        this.start = location.clone();
        this.direction = free;
        simulate();
        int pingTicks = Math.max(0, target.getPing()) / 50;
        this.limitTicks = Math.min(80, 25 + pingTicks * 2);
        this.velocityFlagsBefore = velocityFlags();
        target.setVelocity(new Vector(free.getX() * strength, VERTICAL, free.getZ() * strength));
        return null;
    }

    @Override
    boolean tick(long now) {
        ticks++;
        Location location = target.getLocation();
        World world = location.getWorld();
        if (world == null || !world.equals(start.getWorld()) || location.distanceSquared(start) > 400.0) {
            report(dev.prisma.ac.gui.Lang.t("&7Prova knockback su &f", "&7Knockback test on &f") + target.getName() + dev.prisma.ac.gui.Lang.t(" &7annullata: si e' teletrasportato.", " &7cancelled: they teleported."));
            return true;
        }
        double along = (location.getX() - start.getX()) * direction.getX()
                + (location.getZ() - start.getZ()) * direction.getZ();
        maxAlong = Math.max(maxAlong, along);
        maxRise = Math.max(maxRise, location.getY() - start.getY());
        if (ticks < limitTicks) {
            return false;
        }
        finish();
        return true;
    }

    private void finish() {
        double horizontal = expectedHorizontal <= 0 ? 0 : maxAlong / expectedHorizontal;
        double vertical = expectedVertical <= 0 ? 0 : maxRise / expectedVertical;
        String h = Math.round(horizontal * 100) + "%";
        String v = Math.round(vertical * 100) + "%";
        String numbers = dev.prisma.ac.gui.Lang.t(" &8(orizzontale ", " &8(horizontal ") + String.format(java.util.Locale.ROOT, "%.2f", maxAlong) + "/"
                + String.format(java.util.Locale.ROOT, "%.2f", expectedHorizontal) + dev.prisma.ac.gui.Lang.t(" blocchi = ", " blocks = ") + h
                + dev.prisma.ac.gui.Lang.t(", salita ", ", rise ") + String.format(java.util.Locale.ROOT, "%.2f", maxRise) + "/"
                + String.format(java.util.Locale.ROOT, "%.2f", expectedVertical) + " = " + v + ")";
        String who = "&f" + target.getName();
        String verdict;
        if (horizontal < 0.3 && vertical < 0.35) {
            verdict = dev.prisma.ac.gui.Lang.t("&c&lSOSPETTO &7Prova knockback su ", "&c&lSUSPICIOUS &7Knockback test on ") + who + dev.prisma.ac.gui.Lang.t("&7: la spinta non l'ha quasi mosso (antiknockback)", "&7: the push barely moved them (antiknockback)");
        } else if (horizontal < 0.3) {
            verdict = dev.prisma.ac.gui.Lang.t("&6&lDUBBIO &7Prova knockback su ", "&6&lDOUBTFUL &7Knockback test on ") + who
                    + dev.prisma.ac.gui.Lang.t("&7: poca spinta orizzontale. Puo' averla contrastata coi tasti: ripeti la prova", "&7: little horizontal push. They may have countered it with their keys: repeat the test");
        } else if (vertical < 0.35) {
            verdict = dev.prisma.ac.gui.Lang.t("&6&lDUBBIO &7Prova knockback su ", "&6&lDOUBTFUL &7Knockback test on ") + who + dev.prisma.ac.gui.Lang.t("&7: non e' salito come dovrebbe", "&7: did not rise as expected");
        } else {
            verdict = dev.prisma.ac.gui.Lang.t("&a&lNORMALE &7Prova knockback su ", "&a&lNORMAL &7Knockback test on ") + who + dev.prisma.ac.gui.Lang.t("&7: ha preso la spinta", "&7: took the push");
        }
        double flags = velocityFlags() - velocityFlagsBefore;
        String extra = flags > 0 ? " &c[check velocity: +" + (int) flags + dev.prisma.ac.gui.Lang.t(" segnalazioni]", " flags]") : "";
        if (disturbed) {
            extra += dev.prisma.ac.gui.Lang.t(" &8(e' stato colpito durante la prova: risultato meno affidabile)", " &8(was hit during the test: less reliable result)");
        }
        report(verdict + numbers + extra);
    }

    @Override
    void abort(String why) {
        // the push cannot be removed, and there is no need to
    }

    /** The vanilla client physics, no keys: how far it should move and rise. */
    private void simulate() {
        double vx = strength;
        double vy = VERTICAL;
        double x = 0.0;
        double y = 0.0;
        double top = 0.0;
        // As in LivingEntity#travel: the friction is decided BEFORE moving, with
        // the support of the previous tick. On the first tick it was on the ground.
        boolean groundBefore = true;
        for (int tick = 0; tick < 60; tick++) {
            x += vx;
            y += vy;
            boolean ground = false;
            if (y <= 0.0) {
                y = 0.0;
                vy = 0.0;
                ground = true;
            }
            top = Math.max(top, y);
            vx *= groundBefore ? 0.546 : 0.91;
            if (!ground) {
                vy = (vy - 0.08) * 0.98;
            }
            groundBefore = ground;
            if (ground && vx < 0.003) {
                break;
            }
        }
        this.expectedHorizontal = x;
        this.expectedVertical = top;
    }

    /** "Passable" blocks that still slow down, push or hurt: the test sends no one into them. */
    private static final java.util.Set<String> HAZARDS = java.util.Set.of(
            "LAVA", "WATER", "FIRE", "SOUL_FIRE", "COBWEB", "POWDER_SNOW", "SWEET_BERRY_BUSH",
            "LADDER", "SCAFFOLDING", "BUBBLE_COLUMN", "WITHER_ROSE", "NETHER_PORTAL", "END_PORTAL",
            "END_GATEWAY", "POINTED_DRIPSTONE", "HONEY_BLOCK", "SLIME_BLOCK");

    /** Floors that cannot be landed on. */
    private static final java.util.Set<String> BAD_FLOORS = java.util.Set.of(
            "MAGMA_BLOCK", "CACTUS", "CAMPFIRE", "SOUL_CAMPFIRE", "SLIME_BLOCK", "HONEY_BLOCK",
            "POWDER_SNOW", "SOUL_SAND", "ICE", "PACKED_ICE", "BLUE_ICE", "FROSTED_ICE", "POINTED_DRIPSTONE");

    /**
     * Truly free: air, or something passable that does not slow down
     * and does not hurt (tall grass, flowers, torches). Water, lava, cobwebs,
     * ladders, vines, powder snow: no. A cobweb would make someone who is only
     * slowed down look like an antiknockback; lava would kill.
     */
    static boolean clear(Block block) {
        if (block.getType().isAir()) {
            return true;
        }
        String name = block.getType().name();
        return block.isPassable() && !block.isLiquid() && !HAZARDS.contains(name)
                && !name.endsWith("VINES") && !name.endsWith("VINE") && !name.contains("CARPET")
                && !name.endsWith("_PRESSURE_PLATE") && !name.equals("TRIPWIRE");
    }

    /** Solid and harmless floor: no holes, edges, ice or bouncy blocks. */
    static boolean safeFloor(Block block) {
        return block.getType().isSolid() && !BAD_FLOORS.contains(block.getType().name());
    }

    /**
     * A direction with 3 free blocks (feet, body, head), a high ceiling
     * and a solid, safe floor for up to 3.5 blocks: no lava,
     * void, edges of a bridge or a cliff.
     */
    private static Vector freeDirection(Location location) {
        World world = location.getWorld();
        if (world == null) {
            return null;
        }
        for (int dy = 0; dy <= 3; dy++) {
            if (!clear(location.clone().add(0, dy, 0).getBlock())) {
                return null; // is inside something (cobweb, ladder...) or has a low ceiling
            }
        }
        List<Vector> options = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            double angle = Math.toRadians(i * 45.0);
            options.add(new Vector(-Math.sin(angle), 0.0, Math.cos(angle)).normalize());
        }
        Collections.shuffle(options);
        for (Vector option : options) {
            boolean ok = true;
            for (double d = 0.5; d <= 3.5 && ok; d += 0.5) {
                Location point = location.clone().add(option.clone().multiply(d));
                for (int dy = 0; dy <= 3; dy++) {
                    if (!clear(point.clone().add(0, dy, 0).getBlock())) {
                        ok = false;
                        break;
                    }
                }
                if (ok && !safeFloor(point.clone().add(0, -0.5, 0).getBlock())) {
                    ok = false;
                }
            }
            if (ok) {
                return option;
            }
        }
        return null;
    }

    private double velocityFlags() {
        for (Check check : data.getChecks()) {
            if (check.getName().equals("velocity")) {
                return check.getViolations();
            }
        }
        return 0.0;
    }
}
