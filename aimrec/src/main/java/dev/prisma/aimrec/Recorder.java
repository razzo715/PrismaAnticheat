package dev.prisma.aimrec;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * The recorder. Everything here runs on the client thread and only reads game state: it sends no packet and
 * changes no rotation, input or entity. One row per frame (right after the mouse turned the player, before the
 * frame is drawn) and one row per event (attack or use key pressed or released, an attack sent, a swing that hit
 * nothing). It computes nothing for the analysis: the bench reader (bancoMira) does that.
 *
 * <p>Privacy: the file says only "singleplayer" or "multiplayer"; no address, server name, account name or UUID.
 * Other entities become 1, 2, 3... in order of first appearance, renumbered in every file.
 */
public final class Recorder {
    static final String FORMAT = "1";
    /** Column names, in order. The reader finds columns by name, so new columns go at the end. */
    static final String HEADER = "k,t,tick,pt,fps,gui,dx,dy,sens,invx,invy,raw,cine,yaw,pitch,"
            + "fw,bk,lf,rt,jp,sp,sn,at,us,px,py,pz,eh,vx,vy,vz,gnd,item,chg,"
            + "tid,tk,tx,ty,tz,tw,th,td,tyc,tpc,tye,tpe,tin,thu,"
            + "ev,eid,ek,arg";
    private static final List<String> COLS = Arrays.asList(HEADER.split(","));
    private static final int COLUMNS = COLS.size();
    private static final int TARGET_AT = COLS.indexOf("tid");
    private static final int EVENT_AT = COLS.indexOf("ev");

    /** A target counts within this distance (eyes to the nearest point of its box) ... */
    static final double RANGE = 8.0;
    /** ... and, when the crosshair is not on it, within this angle from the crosshair to its box center. */
    static final double CONE_DEG = 30.0;
    /** A new file every hour. */
    private static final long ROTATE_NS = TimeUnit.HOURS.toNanos(1);
    private static final DateTimeFormatter NAME = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");

    private static boolean armed;
    private static CsvWriter out;
    private static long startNs;
    private static long startTick;
    private static ClientLevel fileLevel;
    private static final Map<Integer, Integer> numbers = new HashMap<>();
    private static long ticks;
    private static double frameDx;
    private static double frameDy;
    private static Item lastItem;
    private static String lastItemId = "";

    // Minecraft.startAttack in progress: did it send an attack, did it swing?
    private static boolean inStartAttack;
    private static boolean attackSent;
    private static boolean swung;
    private static HitResult.Type startType;

    private Recorder() {
    }

    /** The HUD shows REC while this is true. */
    static boolean recording() {
        return armed && out != null;
    }

    // ------------------------------------------------------------------ control

    static void toggle(Minecraft mc) {
        armed = !armed;
        if (armed) {
            if (mc.player != null && mc.level != null && open(mc, mc.level)) {
                mc.player.displayClientMessage(Component.translatable("aimrec.started",
                        out.file().getFileName().toString()), true);
            }
        } else {
            close(false);
            if (mc.player != null) {
                mc.player.displayClientMessage(Component.translatable("aimrec.stopped"), true);
            }
        }
    }

    static void shutdown() {
        close(true);
    }

    /** End of every client tick. */
    static void tick() {
        ticks++;
        if (out != null && out.failed()) {
            armed = false;
            close(false);
        }
    }

    private static boolean open(Minecraft mc, ClientLevel level) {
        close(false);
        Path dir = FabricLoader.getInstance().getGameDir().resolve("prisma-aim");
        String mode = mc.hasSingleplayerServer() ? "singleplayer" : "multiplayer";
        List<String> first = List.of("# prisma-aim format=" + FORMAT + " mc=1.21.11 mode=" + mode, HEADER);
        try {
            Files.createDirectories(dir);
            String stamp = LocalDateTime.now().format(NAME);
            for (int n = 1; out == null; n++) {
                Path file = dir.resolve("aim-" + stamp + (n == 1 ? "" : "-" + n) + ".csv.gz");
                try {
                    out = new CsvWriter(file, first);
                } catch (FileAlreadyExistsException e) {
                    if (n >= 50) {
                        throw e;
                    }
                }
            }
        } catch (IOException e) {
            AimRec.LOG.warn("aimrec: cannot create a file in {}: {}", dir, e.toString());
            armed = false;
            return false;
        }
        startNs = System.nanoTime();
        startTick = ticks;
        fileLevel = level;
        numbers.clear();
        return true;
    }

    private static void close(boolean wait) {
        if (out != null) {
            out.close(wait);
            out = null;
        }
        fileLevel = null;
        numbers.clear();
    }

    // ------------------------------------------------------------------ hooks (client thread)

    /** MouseHandler.handleAccumulatedMovement, before it runs: the mouse counts of this frame, before sensitivity. */
    public static void mouseBefore(double dx, double dy) {
        frameDx = dx;
        frameDy = dy;
    }

    /** MouseHandler.handleAccumulatedMovement, after it ran: the player has turned, the frame is not drawn yet. */
    public static void frame() {
        double dx = frameDx;
        double dy = frameDy;
        frameDx = 0;
        frameDy = 0;
        if (!armed) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        ClientLevel level = mc.level;
        if (p == null || level == null) {
            close(false);
            return;
        }
        if (out == null || level != fileLevel || System.nanoTime() - startNs >= ROTATE_NS) {
            if (!open(mc, level)) {
                return;
            }
        }
        if (mc.isPaused()) {
            return;
        }
        float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);
        Options o = mc.options;
        float yaw = p.getYRot();
        float pitch = p.getXRot();
        Vec3 pos = p.getPosition(pt);
        Vec3 vel = p.getDeltaMovement();
        Item item = p.getMainHandItem().getItem();
        if (item != lastItem) {
            lastItem = item;
            lastItemId = BuiltInRegistries.ITEM.getKey(item).toString();
        }

        CsvLine row = new CsvLine()
                .text("f").num(System.nanoTime() - startNs).num(ticks - startTick).fixed(pt, 4).num(mc.getFps())
                .flag(mc.screen != null)
                .exact(dx).exact(dy)
                .fixed(o.sensitivity().get(), 6).flag(o.invertMouseX().get()).flag(o.invertMouseY().get())
                .flag(o.rawMouseInput().get()).flag(o.smoothCamera)
                .exact(yaw).exact(pitch)
                .flag(o.keyUp.isDown()).flag(o.keyDown.isDown()).flag(o.keyLeft.isDown()).flag(o.keyRight.isDown())
                .flag(o.keyJump.isDown()).flag(o.keySprint.isDown()).flag(o.keyShift.isDown())
                .flag(o.keyAttack.isDown()).flag(o.keyUse.isDown())
                .fixed(pos.x, 4).fixed(pos.y, 4).fixed(pos.z, 4).fixed(p.getEyeHeight(), 4)
                .fixed(vel.x, 4).fixed(vel.y, 4).fixed(vel.z, 4).flag(p.onGround())
                .text(lastItemId).fixed(p.getAttackStrengthScale(0f), 3);
        target(row, p, level, pt, yaw, pitch);
        out.add(row.end(COLUMNS));
    }

    /** KeyMapping.setDown: only attack and use, and only real changes. */
    public static void key(KeyMapping key, boolean down) {
        Minecraft mc = Minecraft.getInstance();
        if (out == null || mc == null || mc.options == null) {
            return;
        }
        if (key == mc.options.keyAttack) {
            event(down ? "atk_down" : "atk_up", null, "");
        } else if (key == mc.options.keyUse) {
            event(down ? "use_down" : "use_up", null, "");
        }
    }

    /** Minecraft.startAttack, at its start. */
    public static void attackStart(Minecraft mc) {
        inStartAttack = true;
        attackSent = false;
        swung = false;
        startType = mc.hitResult == null ? null : mc.hitResult.getType();
    }

    /** Minecraft.startAttack, at every return: a swing without an attack is a miss. */
    public static void attackEnd() {
        if (inStartAttack && swung && !attackSent) {
            String what = startType == HitResult.Type.BLOCK ? "block"
                    : startType == HitResult.Type.ENTITY ? "range" : "air";
            event("miss", null, what);
        }
        inStartAttack = false;
    }

    /** LocalPlayer.swing. */
    public static void swing() {
        if (inStartAttack) {
            swung = true;
        }
    }

    /** MultiPlayerGameMode.attack: the client sends an attack on this entity. Charge as the attack computes it. */
    public static void attack(Player player, Entity target) {
        attackSent = true;
        event("hit", target, fixed3(player.getAttackStrengthScale(0.5f)));
    }

    /** MultiPlayerGameMode.piercingAttack: a spear jab; the client does not know what it hits. */
    public static void piercing() {
        attackSent = true;
        LocalPlayer p = Minecraft.getInstance().player;
        event("stab", null, p == null ? "" : fixed3(p.getAttackStrengthScale(0.5f)));
    }

    // ------------------------------------------------------------------ rows

    private static void event(String what, Entity entity, String arg) {
        if (out == null) {
            return;
        }
        CsvLine row = new CsvLine().text("e").num(System.nanoTime() - startNs).num(ticks - startTick).skipTo(EVENT_AT).text(what);
        if (entity != null) {
            row.num(number(entity)).text(entity instanceof Player ? "p" : "m");
        } else {
            row.text("").text("");
        }
        out.add(row.text(arg).end(COLUMNS));
    }

    private static int number(Entity e) {
        return numbers.computeIfAbsent(e.getId(), k -> numbers.size() + 1);
    }

    private static String fixed3(float v) {
        return new CsvLine().fixed(v, 3).end(1);
    }

    /**
     * The target: the entity whose box the crosshair is on (the nearest one), else the one with its box center
     * nearest to the crosshair within {@link #CONE_DEG}; both within {@link #RANGE}. Players and mobs only.
     * Positions are interpolated with the frame's partial tick, as the frame draws them.
     */
    private static void target(CsvLine row, LocalPlayer p, ClientLevel level, float pt, float yaw, float pitch) {
        Vec3 eye = p.getEyePosition(pt);
        double yr = Math.toRadians(yaw);
        double pr = Math.toRadians(pitch);
        double lx = -Math.sin(yr) * Math.cos(pr);
        double ly = -Math.sin(pr);
        double lz = Math.cos(yr) * Math.cos(pr);
        Vec3 rayEnd = eye.add(lx * RANGE, ly * RANGE, lz * RANGE);

        Entity best = null;
        AABB bestBox = null;
        Vec3 bestPos = null;
        double bestHit = Double.MAX_VALUE;
        double bestAngle = CONE_DEG;
        boolean bestOnCrosshair = false;
        List<Entity> near = level.getEntities(p, p.getBoundingBox().inflate(RANGE + 2.0),
                e -> (e instanceof Player || e instanceof Mob) && e.isAlive() && !e.isSpectator());
        for (Entity e : near) {
            Vec3 at = e.getPosition(pt);
            AABB now = e.getBoundingBox();
            double sx = at.x - e.getX();
            double sy = at.y - e.getY();
            double sz = at.z - e.getZ();
            AABB box = new AABB(now.minX + sx, now.minY + sy, now.minZ + sz, now.maxX + sx, now.maxY + sy, now.maxZ + sz);
            if (nearestDistance(box, eye) > RANGE) {
                continue;
            }
            if (box.contains(eye)) {
                if (!bestOnCrosshair || bestHit > 0) {
                    best = e; bestBox = box; bestPos = at; bestHit = 0; bestOnCrosshair = true;
                }
                continue;
            }
            Optional<Vec3> hit = box.clip(eye, rayEnd);
            if (hit.isPresent()) {
                double d = hit.get().distanceTo(eye);
                if (!bestOnCrosshair || d < bestHit) {
                    best = e; bestBox = box; bestPos = at; bestHit = d; bestOnCrosshair = true;
                }
                continue;
            }
            if (bestOnCrosshair) {
                continue;
            }
            Vec3 c = box.getCenter();
            double cx = c.x - eye.x;
            double cy = c.y - eye.y;
            double cz = c.z - eye.z;
            double len = Math.sqrt(cx * cx + cy * cy + cz * cz);
            double cos = len < 1e-9 ? 1 : (cx * lx + cy * ly + cz * lz) / len;
            double angle = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, cos))));
            if (angle < bestAngle) {
                best = e; bestBox = box; bestPos = at; bestAngle = angle;
            }
        }
        row.skipTo(TARGET_AT);
        if (best == null) {
            return;
        }

        Vec3 c = bestBox.getCenter();
        double needYaw = yawTo(c.x - eye.x, c.z - eye.z);
        double yawCenter = wrap(needYaw - yaw);
        double pitchCenter = pitchTo(c.x - eye.x, c.y - eye.y, c.z - eye.z) - pitch;

        // Edge errors: how far yaw (pitch) must still turn for the crosshair to fall inside the span of the box's
        // corners as seen from the eyes; 0 when it already is. Signed like the center errors: needed - current.
        double yawEdge = 0;
        boolean overFootprint = eye.x >= bestBox.minX && eye.x <= bestBox.maxX && eye.z >= bestBox.minZ && eye.z <= bestBox.maxZ;
        if (!overFootprint) {
            double lo = Double.MAX_VALUE;
            double hi = -Double.MAX_VALUE;
            for (int i = 0; i < 4; i++) {
                double x = (i & 1) == 0 ? bestBox.minX : bestBox.maxX;
                double z = (i & 2) == 0 ? bestBox.minZ : bestBox.maxZ;
                double d = wrap(yawTo(x - eye.x, z - eye.z) - needYaw);
                lo = Math.min(lo, d);
                hi = Math.max(hi, d);
            }
            lo += yawCenter;
            hi += yawCenter;
            yawEdge = lo > 0 ? lo : hi < 0 ? hi : 0;
        }
        double pitchEdge = 0;
        if (!bestBox.contains(eye)) {
            double lo = Double.MAX_VALUE;
            double hi = -Double.MAX_VALUE;
            for (int i = 0; i < 8; i++) {
                double x = (i & 1) == 0 ? bestBox.minX : bestBox.maxX;
                double y = (i & 2) == 0 ? bestBox.minY : bestBox.maxY;
                double z = (i & 4) == 0 ? bestBox.minZ : bestBox.maxZ;
                double d = pitchTo(x - eye.x, y - eye.y, z - eye.z) - pitch;
                lo = Math.min(lo, d);
                hi = Math.max(hi, d);
            }
            pitchEdge = lo > 0 ? lo : hi < 0 ? hi : 0;
        }

        row.num(number(best)).text(best instanceof Player ? "p" : "m")
                .fixed(bestPos.x, 4).fixed(bestPos.y, 4).fixed(bestPos.z, 4)
                .fixed(bestBox.getXsize(), 3).fixed(bestBox.getYsize(), 3)
                .fixed(nearestDistance(bestBox, eye), 4)
                .fixed(yawCenter, 4).fixed(pitchCenter, 4).fixed(yawEdge, 4).fixed(pitchEdge, 4)
                .flag(bestOnCrosshair)
                .num(best instanceof LivingEntity living ? living.hurtTime : 0);
    }

    /** Yaw (Minecraft convention: 0 = +Z, 90 = -X) that looks along (x, z). */
    static double yawTo(double x, double z) {
        return Math.toDegrees(Math.atan2(z, x)) - 90.0;
    }

    /** Pitch (positive = down) that looks along (x, y, z). */
    static double pitchTo(double x, double y, double z) {
        return -Math.toDegrees(Math.atan2(y, Math.sqrt(x * x + z * z)));
    }

    static double wrap(double deg) {
        double d = deg % 360.0;
        if (d >= 180.0) {
            d -= 360.0;
        } else if (d < -180.0) {
            d += 360.0;
        }
        return d;
    }

    private static double nearestDistance(AABB box, Vec3 eye) {
        double x = Math.max(box.minX, Math.min(eye.x, box.maxX)) - eye.x;
        double y = Math.max(box.minY, Math.min(eye.y, box.maxY)) - eye.y;
        double z = Math.max(box.minZ, Math.min(eye.z, box.maxZ)) - eye.z;
        return Math.sqrt(x * x + y * y + z * z);
    }
}
