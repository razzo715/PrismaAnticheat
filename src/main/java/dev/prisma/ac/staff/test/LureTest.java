package dev.prisma.ac.staff.test;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.check.combat.LureCheck;
import dev.prisma.ac.data.PlayerData;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The lure test: an invisible zombie that exists only in the client of the player under test stands in front of the
 * crosshair, beyond the reach of a hit, and shifts sideways by a random amount every few ticks. A human cannot see it and
 * does not follow it; an aimbot or aim assist that takes the target closest to the crosshair is pulled toward it. The
 * {@code lure} check (LureCheck) measures how much the view follows the shifts; this class places and moves the decoy
 * and writes the report.
 *
 * <h3>The decoy</h3>
 * <ul>
 *   <li>a zombie (a hostile mob: no player list entry, nothing for an "anti bot" to check), invisible, silent,
 *       without gravity, with an id from the server's real counter;</li>
 *   <li>at {@code distance} blocks from the eyes along the crosshair (4.0: its nearest side is at least
 *       {@code minGap} beyond the player's reach, so no vanilla click can touch it), with its middle at eye
 *       height;</li>
 *   <li>in segments of {@code holdTicks} ticks: at the start of each one it moves to the crosshair line (the view the
 *       server knows, pitch included: its box center on that line) plus a sideways offset drawn at random
 *       ({@code jitter} blocks, standard deviation, clamped to twice that), the client slides it there over 3 ticks,
 *       and until the next one it keeps its place relative to the player (it moves with the player's steps, not
 *       with the view): someone fighting walks toward the crosshair and would otherwise reach it within a tick or
 *       two. The measure uses only the offsets: the replica follows them, with a segment counter, in a phantom
 *       entity that is never sent (see LureCheck);</li>
 *   <li>never inside a block or behind a wall: where the line from the eyes is not free the decoy keeps its place
 *       relative to the player, and the test ends if the player still comes within reach of it.</li>
 * </ul>
 * Everything runs on the main thread, except the hit on the decoy (Netty thread, RotationListener).
 */
final class LureTest extends ActiveTest {

    private final PlayerData data;
    private final long durationMs;
    private final double distance;
    private final double jitter;
    private final int holdTicks;
    private int holdLeft;
    private int segment;
    private final double minGap;
    private User user;
    private UUID world;
    private int entityId;
    /** Where the CLIENT has the decoy (sum of the quantized movements). */
    private double lx;
    private double ly;
    private double lz;
    /** Anchor in front of the crosshair and the sideways direction of the offsets. */
    private double ax;
    private double ay;
    private double az;
    /** The anchor relative to the eyes, kept between two segments (and where the next anchor is blocked). */
    private double relX;
    private double relY;
    private double relZ;
    private double sideX;
    private double sideZ;
    private long endsAt;
    private boolean spawned;
    /** The replica's phantom: only the offsets (never sent to the client). */
    private int phantomId;
    private double offset;
    /** The eyes at the previous tick (NaN before the first), for the lead that cancels the client's interpolation. */
    private double lastEyeX = Double.NaN;
    private double lastEyeY;
    private double lastEyeZ;
    /** Ticks in which the decoy could not follow the crosshair (a wall in front). */
    private int blocked;

    LureTest(PrismaPlugin plugin, Player target, PlayerData data, UUID staff, boolean automatic) {
        super(plugin, target, staff, automatic);
        this.data = data;
        this.durationMs = (long) (Math.max(2.0, Math.min(30.0, value("seconds", 8.0))) * 1000.0);
        this.distance = Math.max(3.6, Math.min(6.0, value("distance", 4.0)));
        this.jitter = Math.max(0.1, Math.min(1.5, value("jitter", 0.8)));
        this.holdTicks = (int) Math.max(2.0, Math.min(20.0, value("holdTicks", 6.0)));
        this.minGap = Math.max(0.3, Math.min(2.0, value("minGap", 0.6)));
    }

    private double value(String key, double fallback) {
        return plugin.getSettings().getCheckValue("lure", key, fallback);
    }

    @Override
    String name() {
        return "lure";
    }

    /** Spawns the decoy. @return null if started, otherwise the reason. */
    String launch() {
        GameMode mode = target.getGameMode();
        if (mode == GameMode.CREATIVE || mode == GameMode.SPECTATOR) {
            return dev.prisma.ac.gui.Lang.t("e' in ", "is in ") + mode.name().toLowerCase(java.util.Locale.ROOT);
        }
        if (target.isDead() || target.isInsideVehicle()) {
            return target.isDead() ? dev.prisma.ac.gui.Lang.t("e' morto", "is dead") : dev.prisma.ac.gui.Lang.t("e' su un veicolo", "is in a vehicle");
        }
        if (data.isBedrockClient()) {
            return dev.prisma.ac.gui.Lang.t("gioca da Bedrock (Geyser)", "plays from Bedrock (Geyser)");
        }
        if (!data.hasTickClock() || !data.getEntityView().isAcking()) {
            return dev.prisma.ac.gui.Lang.t("client senza fine tick o transazioni", "client without tick end or transactions");
        }
        if (AuraBot.of(target.getUniqueId()) != null || data.getLureCheck().getLureId() != Integer.MIN_VALUE) {
            return dev.prisma.ac.gui.Lang.t("ha gia' un bot o un'esca addosso", "already has a bot or a decoy on them");
        }
        user = PacketEvents.getAPI().getPlayerManager().getUser(target);
        if (user == null) {
            return dev.prisma.ac.gui.Lang.t("non e' ancora connesso del tutto", "is not fully connected yet");
        }
        world = target.getWorld().getUID();
        if (!anchor(target.getEyeLocation())) {
            return dev.prisma.ac.gui.Lang.t("davanti al mirino non c'e' spazio libero", "there is no free space in front of the crosshair");
        }
        entityId = nextEntityId();
        lx = ax;
        ly = ay;
        lz = az;
        user.sendPacketSilently(new WrapperPlayServerSpawnEntity(entityId, Optional.of(UUID.randomUUID()),
                EntityTypes.ZOMBIE, new Vector3d(lx, ly, lz), 0.0f, 0.0f, 0.0f, 0,
                Optional.of(new Vector3d(0.0, 0.0, 0.0))));
        List<EntityData<?>> meta = new ArrayList<>();
        meta.add(new EntityData<>(0, EntityDataTypes.BYTE, (byte) 0x20)); // invisible
        meta.add(new EntityData<>(4, EntityDataTypes.BOOLEAN, true)); // silent
        meta.add(new EntityData<>(5, EntityDataTypes.BOOLEAN, true)); // no gravity
        user.sendPacketSilently(new WrapperPlayServerEntityMetadata(entityId, meta));
        spawned = true;
        // the replica follows it like any other mob: where the client draws it, tick by tick
        dev.prisma.ac.data.ClientEntityView.noteMobDimensions(entityId, LureCheck.WIDTH, LureCheck.HEIGHT,
                dev.prisma.ac.util.Clock.millis());
        long seq = data.getTransactions().lastSentSeq();
        data.getEntityView().onSpawn(entityId, lx, ly, lz, seq, false);
        phantomId = -entityId - 1;
        offset = 0.0;
        data.getEntityView().onSpawn(phantomId, lx, ly, lz, seq, false);
        data.getLureCheck().beginTest(entityId, phantomId, lz);
        segment = 0;
        holdLeft = 1;
        endsAt = dev.prisma.ac.util.Clock.millis() + durationMs;
        if (!automatic) {
            report(dev.prisma.ac.gui.Lang.t("&7Prova esca su &f", "&7Lure test on &f") + target.getName()
                    + dev.prisma.ac.gui.Lang.t("&7: un'esca invisibile davanti al mirino per ", "&7: an invisible decoy in front of the crosshair for ")
                    + durationMs / 1000 + dev.prisma.ac.gui.Lang.t(" s. Funziona mentre combatte e clicca.", " s. It works while they fight and click."));
        }
        return null;
    }

    @Override
    boolean tick(long now) {
        GameMode mode = target.getGameMode();
        if (target.isDead() || mode == GameMode.CREATIVE || mode == GameMode.SPECTATOR
                || target.isInsideVehicle() || !target.getWorld().getUID().equals(world)) {
            abort(dev.prisma.ac.gui.Lang.t("stato cambiato", "state changed"));
            if (!automatic) {
                report(dev.prisma.ac.gui.Lang.t("&7Prova esca su &f", "&7Lure test on &f") + target.getName()
                        + dev.prisma.ac.gui.Lang.t(" &7annullata: e' morto, ha cambiato mondo o modalita' o e' salito su un veicolo.",
                        " &7cancelled: they died, changed world or game mode, or got into a vehicle."));
            }
            return true;
        }
        if (now >= endsAt) {
            finish();
            return true;
        }
        Location eye = target.getEyeLocation();
        // the client draws a mob 1/3 of the way to each new position per tick: following a player who moves v per
        // tick it stays 2v behind, toward them. Leading by 2v keeps the drawn decoy where it is meant to be.
        double leadX = 0.0;
        double leadY = 0.0;
        double leadZ = 0.0;
        if (!Double.isNaN(lastEyeX)) {
            leadX = Math.max(-1.0, Math.min(1.0, 2.0 * (eye.getX() - lastEyeX)));
            leadY = Math.max(-1.0, Math.min(1.0, 2.0 * (eye.getY() - lastEyeY)));
            leadZ = Math.max(-1.0, Math.min(1.0, 2.0 * (eye.getZ() - lastEyeZ)));
        }
        lastEyeX = eye.getX();
        lastEyeY = eye.getY();
        lastEyeZ = eye.getZ();
        if (--holdLeft > 0) {
            // within the segment the decoy moves with the player's steps only: same offset, same place relative
            // to the eyes
            moveTo(eye.getX() + relX + sideX * offset + leadX, eye.getY() + relY + leadY,
                    eye.getZ() + relZ + sideZ * offset + leadZ, Double.NaN);
        } else {
            holdLeft = holdTicks;
            // a new segment: the crosshair line (where a wall is in the way the anchor keeps its place relative to
            // the player) plus a new sideways offset drawn at random; the client slides there over 3 ticks
            if (!anchor(eye)) {
                blocked++;
            }
            double next = ThreadLocalRandom.current().nextGaussian() * jitter;
            next = Math.max(-2.0 * jitter, Math.min(2.0 * jitter, next));
            segment++;
            data.getLureCheck().onSegment(segment, next);
            moveTo(eye.getX() + relX + sideX * next + leadX, eye.getY() + relY + leadY,
                    eye.getZ() + relZ + sideZ * next + leadZ, next);
        }
        // where the client draws it (the replica), or where it was sent without the lead
        double[] drawn = data.getEntityView().displayCenter(entityId);
        double near = drawn == null ? nearest(eye, lx - leadX, ly - leadY + LureCheck.HEIGHT / 2.0, lz - leadZ)
                : Math.min(nearest(eye, drawn[0], drawn[1] + LureCheck.HEIGHT / 2.0, drawn[2]),
                nearest(eye, drawn[4], drawn[5] + LureCheck.HEIGHT / 2.0, drawn[6]));
        if (near < reach() + minGap * 0.6) {
            // the decoy could not keep its distance (a wall, a sudden dash, a teleport): it must never be within a
            // click
            finish();
            return true;
        }
        return false;
    }

    /**
     * Puts the anchor so that the CENTER of the decoy's box lies on the crosshair line (pitch included): aim assists
     * rank the targets by the angle between the crosshair and the center of each box, and while a player aims at
     * the upper body of a mob two or three blocks away, that mob's center is 10-15 degrees below the crosshair, so
     * the decoy comes first. Its distance keeps the box's nearest point beyond reach + minGap.
     * @return false if there is no free line of sight or the spot is inside blocks.
     */
    private boolean anchor(Location eye) {
        World w = eye.getWorld();
        if (w == null) {
            return false;
        }
        double reach = reach();
        double yawRad = Math.toRadians(eye.getYaw());
        double pitchRad = Math.toRadians(Math.max(-60.0, Math.min(60.0, eye.getPitch())));
        double dirX = -Math.sin(yawRad) * Math.cos(pitchRad);
        double dirY = -Math.sin(pitchRad);
        double dirZ = Math.cos(yawRad) * Math.cos(pitchRad);
        double d = Math.max(distance, reach + minGap + LureCheck.WIDTH * 0.75);
        double cx = 0.0;
        double cy = 0.0;
        double cz = 0.0;
        for (int i = 0; i < 6; i++) {
            cx = eye.getX() + dirX * d;
            cy = eye.getY() + dirY * d;
            cz = eye.getZ() + dirZ * d;
            if (nearest(eye, cx, cy, cz) >= reach + minGap) {
                break;
            }
            d += 0.5;
        }
        if (nearest(eye, cx, cy, cz) < reach + minGap) {
            return false;
        }
        double feet = cy - LureCheck.HEIGHT / 2.0;
        Vector toSpot = new Vector(cx - eye.getX(), cy - eye.getY(), cz - eye.getZ());
        if (w.rayTraceBlocks(eye, toSpot.clone().normalize(), toSpot.length() + LureCheck.WIDTH,
                FluidCollisionMode.NEVER, true) != null) {
            return false;
        }
        for (double y = feet; y <= feet + LureCheck.HEIGHT; y += 0.9) {
            if (!w.getBlockAt((int) Math.floor(cx), (int) Math.floor(y), (int) Math.floor(cz)).isPassable()) {
                return false;
            }
        }
        double horizontal = Math.max(1e-6, Math.hypot(dirX, dirZ));
        ax = cx;
        ay = feet;
        az = cz;
        relX = cx - eye.getX();
        relY = feet - eye.getY();
        relZ = cz - eye.getZ();
        sideX = dirZ / horizontal;
        sideZ = -dirX / horizontal;
        return true;
    }

    /** Distance from the eyes to the nearest point of the decoy's box centered at (x, y, z). */
    private static double nearest(Location eye, double x, double y, double z) {
        double half = LureCheck.WIDTH / 2.0;
        double px = Math.max(x - half, Math.min(x + half, eye.getX()));
        double py = Math.max(y - LureCheck.HEIGHT / 2.0, Math.min(y + LureCheck.HEIGHT / 2.0, eye.getY()));
        double pz = Math.max(z - half, Math.min(z + half, eye.getZ()));
        return Math.sqrt((px - eye.getX()) * (px - eye.getX()) + (py - eye.getY()) * (py - eye.getY())
                + (pz - eye.getZ()) * (pz - eye.getZ()));
    }

    /** The player's reach for entities: the attribute where the server has it, 3 otherwise. */
    private double reach() {
        try {
            org.bukkit.attribute.Attribute attribute = org.bukkit.Registry.ATTRIBUTE.get(
                    org.bukkit.NamespacedKey.minecraft("entity_interaction_range"));
            if (attribute != null) {
                org.bukkit.attribute.AttributeInstance instance = target.getAttribute(attribute);
                if (instance != null) {
                    return Math.max(3.0, instance.getValue());
                }
            }
        } catch (Throwable older) {
            // server without the attribute
        }
        return 3.0;
    }

    /** Moves the decoy; with a {@code nextOffset} (not NaN) it is a new segment and the phantom gets it too. */
    private void moveTo(double x, double y, double z, double nextOffset) {
        long qx = Math.round((x - lx) * 4096.0);
        long qy = Math.round((y - ly) * 4096.0);
        long qz = Math.round((z - lz) * 4096.0);
        if (Math.abs(qx) > 32000 || Math.abs(qy) > 32000 || Math.abs(qz) > 32000) {
            // too far for a relative movement (the player teleported): the test ends
            endsAt = 0L;
            return;
        }
        boolean segmentStart = !Double.isNaN(nextOffset);
        if (!segmentStart && qx == 0L && qy == 0L && qz == 0L) {
            return;
        }
        double dx = qx / 4096.0;
        double dy = qy / 4096.0;
        double dz = qz / 4096.0;
        lx += dx;
        ly += dy;
        lz += dz;
        user.sendPacketSilently(new WrapperPlayServerEntityRelativeMove(entityId, dx, dy, dz, false));
        long seq = data.getTransactions().lastSentSeq();
        data.getEntityView().onRelativeMove(entityId, dx, dy, dz, seq);
        if (!segmentStart) {
            return;
        }
        // the phantom: the change of the offset alone (x) and the segment counter (z), in the same packet and
        // transaction
        double step = Math.round((nextOffset - offset) * 4096.0) / 4096.0;
        offset += step;
        data.getEntityView().onRelativeMove(phantomId, step, 0.0, 1.0, seq);
    }

    @Override
    void abort(String why) {
        despawn();
        data.getLureCheck().endTest();
    }

    private void finish() {
        despawn();
        double[] r = data.getLureCheck().endTest();
        double gain = r[0];
        double z = r[1];
        int ticks = (int) r[2];
        int hits = (int) r[4];
        boolean suspicious = hits > 0 || r[5] > 0;
        String who = "&f" + target.getName();
        String numbers = dev.prisma.ac.gui.Lang.t(" &8(segue l'esca al ", " &8(follows the decoy at ")
                + (Double.isNaN(gain) ? "-" : Math.round(gain * 100.0) + "%")
                + ", z " + (Double.isNaN(z) ? "-" : String.valueOf(dev.prisma.ac.math.MathUtil.round(z, 1)))
                + dev.prisma.ac.gui.Lang.t(", segmenti giudicati ", ", judged segments ") + ticks
                + dev.prisma.ac.gui.Lang.t(" (con le prove prima ", " (with the earlier tests ") + (int) r[3] + ")"
                + dev.prisma.ac.gui.Lang.t(", colpi sull'esca ", ", hits on the decoy ") + hits
                + (blocked > 0 ? dev.prisma.ac.gui.Lang.t(", tick con un muro davanti ", ", ticks with a wall in front ") + blocked : "") + ")";
        String verdict;
        if (suspicious) {
            verdict = dev.prisma.ac.gui.Lang.t("&c&lSOSPETTO &7Prova esca su ", "&c&lSUSPICIOUS &7Lure test on ") + who
                    + (hits > 0 ? dev.prisma.ac.gui.Lang.t("&7: ha colpito l'esca invisibile oltre la portata", "&7: hit the invisible decoy beyond reach")
                    : dev.prisma.ac.gui.Lang.t("&7: la mira segue un'esca che non puo' vedere", "&7: the aim follows a decoy they cannot see"));
        } else if (ticks < 8) {
            verdict = dev.prisma.ac.gui.Lang.t("&7Prova esca su ", "&7Lure test on ") + who
                    + dev.prisma.ac.gui.Lang.t("&7: troppo pochi segmenti giudicabili, ripetila mentre combatte", "&7: too few judgeable segments, repeat it while they fight");
        } else {
            verdict = dev.prisma.ac.gui.Lang.t("&a&lNORMALE &7Prova esca su ", "&a&lNORMAL &7Lure test on ") + who
                    + dev.prisma.ac.gui.Lang.t("&7: la mira non segue l'esca", "&7: the aim does not follow the decoy");
        }
        // automatic tests run often: staff hear only about the suspicious ones
        if (!automatic || suspicious) {
            report(verdict + numbers);
        }
    }

    private void despawn() {
        if (!spawned) {
            return;
        }
        spawned = false;
        data.getEntityView().onDestroy(new int[]{entityId, phantomId});
        if (user != null) {
            try {
                user.sendPacketSilently(new WrapperPlayServerDestroyEntities(entityId));
            } catch (Throwable ignored) {
                // already disconnected
            }
        }
    }

    /** An id from the server's real counter (like the aurabot test). */
    private static int nextEntityId() {
        try {
            return io.github.retrooper.packetevents.util.SpigotReflectionUtil.generateEntityId();
        } catch (Throwable unavailable) {
            try {
                Object unsafe = org.bukkit.Bukkit.getUnsafe();
                return (Integer) unsafe.getClass().getMethod("nextEntityId").invoke(unsafe);
            } catch (Throwable notPaper) {
                return 850_000_000 + ThreadLocalRandom.current().nextInt(40_000_000);
            }
        }
    }
}
