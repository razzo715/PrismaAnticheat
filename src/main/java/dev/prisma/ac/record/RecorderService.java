package dev.prisma.ac.record;

import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Recorder of rotation traces to CSV.
 *
 * <h3>Why it exists</h3>
 * I was able to verify the math of check 1 against the client code:
 * either the deltas are integer multiples of the quantum or they are not, there is no opinion.
 * The statistical checks, no. The thresholds for "too regular" or "ratio too
 * constant" cannot be validated in simulation, because I invented my model of a
 * human player myself, and a real human does not behave like that.
 *
 * The only honest way is to record real, labeled matches and tune the
 * thresholds on those. This is the tool to do it. It is the same path as
 * MX with its /mx dataset.
 *
 * <h3>Threading</h3>
 * Rows are queued from the Netty thread into a concurrent queue, without touching
 * the disk. Flushing to file is done by an asynchronous Bukkit task.
 */
public final class RecorderService {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final String HEADER =
            "tick,yaw,pitch,deltaYaw,deltaPitch,onGround,inCombat,sensLocked,sensPercent,targetAngle";

    /**
     * the secret salt of {@link #anonymousId}. It is in the plugin folder and never in {@code records/}:
     * whoever gets the recordings must not get the salt too, or they could compute the id of every UUID they know.
     */
    public static final String SALT_FILE = "record-salt.txt";

    private final File folder;
    private final byte[] salt;
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();

    public RecorderService(File pluginFolder) {
        this.folder = new File(pluginFolder, "records");
        if (!folder.exists() && !folder.mkdirs()) {
            throw new IllegalStateException(dev.prisma.ac.gui.Lang.t("Impossibile creare ", "Unable to create ") + folder.getAbsolutePath());
        }
        this.salt = loadSalt(new File(pluginFolder, SALT_FILE));
    }

    /**
     * the salt from its file, or 32 new random bytes written to it at the first start (or when the file is
     * damaged). If it cannot be written the salt lives until the restart: the ids stay anonymous, they only change
     * at the next start.
     */
    private static byte[] loadSalt(File file) {
        if (file.isFile()) {
            try {
                byte[] read = HexFormat.of().parseHex(Files.readString(file.toPath(), StandardCharsets.UTF_8).trim());
                if (read.length >= 16) {
                    return read;
                }
            } catch (IOException | IllegalArgumentException ignored) {
                // damaged: a new one below
            }
        }
        byte[] fresh = new byte[32];
        new SecureRandom().nextBytes(fresh);
        try {
            Files.writeString(file.toPath(), HexFormat.of().formatHex(fresh) + System.lineSeparator(),
                    StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // anonymous anyway, only not stable after a restart
        }
        return fresh;
    }

    /**
     * the player in the name of a recording, instead of the name: the first 8 hex digits of
     * HMAC-SHA256(salt, UUID). The same player on the same server always gets the same id (the recordings of one
     * person can still be grouped), but without the salt neither the name nor the UUID can be found from it. Who
     * a file belongs to is in the staff log on the server (/prisma record logs the name and the file).
     */
    public String anonymousId(UUID uuid) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(salt, "HmacSHA256"));
            byte[] hash = mac.doFinal(uuid.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 4);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException(exception); // HmacSHA256 is in every JDK
        }
    }

    private static final class Session {
        final File file;
        final Queue<String> pending = new ConcurrentLinkedQueue<>();
        long tick;
        boolean movementHeaderWritten;
        boolean aimHeaderWritten;
        boolean placeHeaderWritten;
        boolean inputHeaderWritten;
        boolean vehicleHeaderWritten;
        /** Client tick of the last #PLACE (the release of the sneak is measured from it). */
        long lastPlaceClientTick = Long.MIN_VALUE;

        Session(File file) {
            this.file = file;
        }
    }

    /**
     * Starts recording. label only serves to tag the file: legit, cheat, ... The file is
     * {@code <label>_<anonymousId>_<yyyyMMdd-HHmmss>.csv} (no player name, see {@link #anonymousId}).
     */
    public File start(PlayerData data, String label) {
        String safeLabel = label.replaceAll("[^a-zA-Z0-9_-]", "");
        String fileName = safeLabel + "_" + anonymousId(data.getUuid())
                + "_" + LocalDateTime.now().format(STAMP) + ".csv";
        File file = new File(folder, fileName);
        Session session = new Session(file);
        session.pending.add(HEADER);
        sessions.put(data.getUuid(), session);
        return file;
    }

    /** Stops recording and returns the file, or null if it was not recording. */
    public File stop(UUID uuid) {
        Session session = sessions.remove(uuid);
        if (session == null) {
            return null;
        }
        flush(session);
        return session.file;
    }

    public boolean isRecording(UUID uuid) {
        return sessions.containsKey(uuid);
    }

    public static final String AIM_HEADER =
            "#AIM tick,target,eyeX,eyeY,eyeZ,earlyX,earlyY,earlyZ,lateX,lateY,lateZ,width,height,yaw,pitch,"
                    + "hitAgo,players,near,nearAngle,nearDistance,nearEarlyX,nearEarlyY,nearEarlyZ,"
                    + "nearLateX,nearLateY,nearLateZ,nearWidth,nearHeight,click,"
                    + "mobs,mob,mobAngle,mobDistance,mobEarlyX,mobEarlyY,mobEarlyZ,"
                    + "mobLateX,mobLateY,mobLateZ,mobWidth,mobHeight";

    /** how far (blocks) the #AIM rows look for the player closest to the crosshair. */
    public static final double NEAR_DISTANCE = 8.0;

    /**
     * 0.12.1: one #AIM row at every client tick end: the target (the last one hit), the eyes at tick start
     * and where the client DREW it (early and late candidates of the entity replica), with the final rotation
     * of the tick. The targetAngle column looks at the target where the server sees it: to redo a killaura's
     * aim (AI, Interpolation...) outside the server these numbers are needed. {@code tick} is that of the next
     * rotation row, as for #MOVE.
     *
     * after {@code pitch} (the columns before it are as they were): {@code hitAgo} ms since the last hit
     * given (empty: never); {@code players} how many players the client draws within {@link #NEAR_DISTANCE}
     * blocks (spectators, dead, invisible, vanished, Bedrock and NPCs do not count; empty: not known in this
     * tick); {@code near} the one of them closest to the crosshair at the tick end, hit or not, with the angle
     * between the crosshair and its box (degrees, 0 = on it), its distance, where the client drew it and its box
     * size (empty: nobody); {@code click} 1 when a click (an attack or an arm swing) arrived in the tick, else 0:
     * without a hit {@code stillsnap} counts a tick only with a click, and the hits alone do not say it.
     *
     * after {@code click}: the same for the mob closest to the crosshair within {@link #NEAR_DISTANCE}
     * blocks: {@code mobs} how many mobs with a known size, {@code mob}, {@code mobAngle}, {@code mobDistance},
     * where the client drew it, {@code mobWidth} and {@code mobHeight} (empty: none). The target columns hold the
     * last entity hit: the box of a mob aimed at before the first hit on it (the zombie of /prisma target) is
     * here.
     */
    public void recordAim(UUID uuid, String payload) {
        Session session = sessions.get(uuid);
        if (session == null) {
            return;
        }
        if (!session.aimHeaderWritten) {
            session.pending.add(AIM_HEADER);
            session.aimHeaderWritten = true;
        }
        session.pending.add("#AIM " + session.tick + "," + payload);
    }

    private static final String MOVEMENT_HEADER =
            "#MOVE tick,deltaX,deltaY,deltaZ,groundTrusted,predictable,reason,allowed,actual,offset,"
                    + "claimedGround,groundStart,groundEnd,maxUp,verticalOffset,downwardOffset,ticks";

    /**
     * Movement rows, marked with #MOVE so they don't mix with the
     * rotation rows. The first traces you sent me contained only the aim,
     * and without the position there was no way to understand why the
     * prediction engine did not trigger. With these columns you can see tick by
     * tick what it predicted, what really happened and why it stayed silent.
     */
    public void recordMovement(PlayerData data, dev.prisma.ac.data.MovementUpdate update,
                               dev.prisma.ac.prediction.Prediction prediction) {
        Session session = sessions.get(data.getUuid());
        if (session == null || prediction == null) {
            return;
        }
        if (!session.movementHeaderWritten) {
            session.pending.add(MOVEMENT_HEADER);
            session.movementHeaderWritten = true;
        }
        session.pending.add("#MOVE " + session.tick
                + "," + update.getDeltaX()
                + "," + update.getDeltaY()
                + "," + update.getDeltaZ()
                + "," + data.isGroundTrusted()
                + "," + prediction.isPredictable()
                + "," + (prediction.getReason() == null ? "-" : prediction.getReason())
                + "," + prediction.getAllowed()
                + "," + prediction.getActual()
                + "," + prediction.getOffset()
                + "," + update.isOnGround()
                + "," + prediction.isGroundAtStart()
                + "," + prediction.isGroundAtEnd()
                + "," + prediction.getMaxUp()
                + "," + prediction.getVerticalOffset()
                + "," + prediction.getDownwardOffset()
                + "," + prediction.getTicks());
    }

    private static final String PLACE_HEADER =
            "#PLACE tick,clientTick,blockX,blockY,blockZ,face,cursorX,cursorY,cursorZ,inside,feetX,feetY,feetZ,"
                    + "yaw,pitch,forward,strafe,jump,sneak,sprint,onGround,sensQuantum";

    /**
     * 0.12.1: one #PLACE row for each right click on a block (USE_ITEM_ON), from the Netty thread: the clicked
     * block and face, the exact point (packet floats), the feet of the last movement, the last rotation received
     * BEFORE the click (the one of the click's tick is the next rotation row, if it changes), the declared keys
     * (1.21.2+), sprint, ground and the mouse quantum. It is used to compare real builds (by hand and with
     * scaffolds) outside the server. {@code tick} is that of the next rotation row, as for #MOVE.
     */
    public void recordPlace(PlayerData data, int face, float cx, float cy, float cz, int bx, int by, int bz,
                            int inside) {
        Session session = sessions.get(data.getUuid());
        if (session == null) {
            return;
        }
        if (!session.placeHeaderWritten) {
            session.pending.add(PLACE_HEADER);
            session.placeHeaderWritten = true;
        }
        dev.prisma.ac.data.MovementContext c = data.getContext();
        double[] feet = data.getPacketPosition();
        session.lastPlaceClientTick = data.getClientTick();
        session.pending.add("#PLACE " + session.tick
                + "," + data.getClientTick()
                + "," + bx + "," + by + "," + bz + "," + face
                + "," + cx + "," + cy + "," + cz + "," + inside
                + "," + (feet == null ? "" : feet[0]) + "," + (feet == null ? "" : feet[1])
                + "," + (feet == null ? "" : feet[2])
                + "," + c.yaw + "," + c.pitch
                + "," + c.inputForward + "," + c.inputSideways + "," + c.inputJump + "," + c.packetSneaking
                + "," + c.packetSprinting + "," + data.isOnGround()
                + "," + data.getSensitivity().getQuantum());
    }

    private static final String INPUT_HEADER =
            "#INPUT tick,clientTick,source,forward,strafe,jump,sneak,sprint,onGround,feetX,feetY,feetZ,"
                    + "offsetX,offsetZ,ticksSincePlace";

    /**
     * One #INPUT row each time the client changes its keys, from the Netty thread: source {@code input} (the
     * PLAYER_INPUT packet of 1.21.2+, sent only when a key changes: forward/strafe/jump/sneak/sprint are the keys),
     * {@code action} (START/STOP_SNEAKING of the clients that still send the sneak as an action) or {@code via}
     * (a proxy that invents the input packet: only sneak is real). The feet of the last movement and their offset
     * inside the block (0..1) tell how far from the edge the sneak started or ended; ticksSincePlace is the number
     * of client ticks since the last #PLACE, to measure how soon the sneak is released after a block (Eagle
     * releases it as soon as the block is under the feet, a hand needs its reaction time). {@code tick} is that of
     * the next rotation row, as for #MOVE.
     */
    public void recordInput(PlayerData data, String source) {
        Session session = sessions.get(data.getUuid());
        if (session == null) {
            return;
        }
        if (!session.inputHeaderWritten) {
            session.pending.add(INPUT_HEADER);
            session.inputHeaderWritten = true;
        }
        dev.prisma.ac.data.MovementContext c = data.getContext();
        double[] feet = data.getPacketPosition();
        long clientTick = data.getClientTick();
        session.pending.add("#INPUT " + session.tick
                + "," + clientTick
                + "," + source
                + "," + c.inputForward + "," + c.inputSideways + "," + c.inputJump + "," + c.packetSneaking
                + "," + c.inputSprint + "," + data.isOnGround()
                + "," + (feet == null ? "" : feet[0]) + "," + (feet == null ? "" : feet[1])
                + "," + (feet == null ? "" : feet[2])
                + "," + (feet == null ? "" : feet[0] - Math.floor(feet[0]))
                + "," + (feet == null ? "" : feet[2] - Math.floor(feet[2]))
                + "," + (session.lastPlaceClientTick == Long.MIN_VALUE ? "" : clientTick - session.lastPlaceClientTick));
    }

    public static final String VEHICLE_HEADER =
            "#VEHICLE tick,clientTick,x,y,z,yaw,pitch,onGround,paddleLeft,paddleRight,forward,strafe,type,control,"
                    + "ground,supportedAgo,waterAgo,bounceAgo,mountedAgo,correctedAgo,pushedAgo,ping";

    /**
     * one #VEHICLE row for each VEHICLE_MOVE (the client driving a vehicle sends one every tick), from
     * the Netty thread: the position and the rotation of the vehicle and the ground flag, as the packet declares
     * them; the paddles of the STEER_BOAT that came before it in the same tick, which are the keys the boat used
     * in THAT tick (left paddle = forward, or right without left; right paddle = forward, or left without right;
     * empty: no STEER_BOAT since the previous VEHICLE_MOVE); {@code forward} and {@code strafe}, the keys of the
     * last PLAYER_INPUT, which the boat uses from the NEXT tick (empty: not known); the vehicle type and whether the
     * player steers it (1 yes, 0 no, -1 unknown); {@code ground}, the block under the centre of a boat, and how
     * many ms ago the main thread last saw a solid block, water and a bouncing block under it, the player got on,
     * the server corrected the vehicle and the vehicle got a push (empty: never); the ping in ms. It is used to
     * check the boat physics on real laps outside the server. {@code tick} is that of the next rotation row, as
     * for #MOVE.
     */
    public void recordVehicle(PlayerData data, double x, double y, double z, float yaw, float pitch,
                              boolean onGround) {
        Session session = sessions.get(data.getUuid());
        if (session == null) {
            return;
        }
        if (!session.vehicleHeaderWritten) {
            session.pending.add(VEHICLE_HEADER);
            session.vehicleHeaderWritten = true;
        }
        dev.prisma.ac.data.MovementContext c = data.getContext();
        long now = dev.prisma.ac.util.Clock.millis();
        boolean paddles = c.paddleFresh;
        boolean keys = c.inputKnown;
        session.pending.add("#VEHICLE " + session.tick
                + "," + data.getClientTick()
                + "," + x + "," + y + "," + z
                + "," + yaw + "," + pitch + "," + onGround
                + "," + (paddles ? String.valueOf(c.paddleLeft) : "")
                + "," + (paddles ? String.valueOf(c.paddleRight) : "")
                + "," + (keys ? String.valueOf(c.inputForward) : "")
                + "," + (keys ? String.valueOf(c.inputSideways) : "")
                + "," + c.vehicleTypeName
                + "," + c.vehicleControl
                + "," + c.vehicleGround
                + "," + ago(now, c.vehicleSupportedAt)
                + "," + ago(now, c.vehicleWaterAt)
                + "," + ago(now, c.vehicleBounceAt)
                + "," + ago(now, c.vehicleMountedAt)
                + "," + ago(now, c.vehicleCorrectedAt)
                + "," + ago(now, c.vehiclePushedAt)
                + "," + data.getTransactionPing());
    }

    /** Milliseconds since an instant, or empty if it never happened. */
    private static String ago(long now, long at) {
        return at == 0L ? "" : String.valueOf(now - at);
    }

    /** Called from the Netty thread: it just queues a string. */
    public void record(PlayerData data, RotationUpdate update) {
        Session session = sessions.get(data.getUuid());
        if (session == null) {
            return;
        }
        session.pending.add(session.tick++
                + "," + update.getTo().getX()
                + "," + update.getTo().getY()
                + "," + update.getDeltaYaw()
                + "," + update.getDeltaPitch()
                + "," + data.isOnGround()
                + "," + data.isInCombat(3000L)
                + "," + data.getSensitivity().isLocked()
                + "," + (int) data.getSensitivity().getPercent()
                + "," + data.angleToTarget(update.getTo().getX(), update.getTo().getY()));
    }

    /** Called from an asynchronous task: writes to disk whatever has accumulated. */
    public void flushAll() {
        for (Session session : sessions.values()) {
            flush(session);
        }
    }

    private void flush(Session session) {
        // 0.12.1: stop() (main thread) and flushAll() (asynchronous) can drain the same queue at the same time:
        // one at a time, so the rows stay in order
        synchronized (session) {
            flushLocked(session);
        }
    }

    private void flushLocked(Session session) {
        if (session.pending.isEmpty()) {
            return;
        }
        StringBuilder builder = new StringBuilder();
        String line;
        while ((line = session.pending.poll()) != null) {
            builder.append(line).append(System.lineSeparator());
        }
        try {
            Files.write(session.file.toPath(),
                    builder.toString().getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException exception) {
            throw new IllegalStateException(dev.prisma.ac.gui.Lang.t("Scrittura fallita su ", "Write failed on ") + session.file.getName(), exception);
        }
    }

    public void stopAll() {
        for (UUID uuid : sessions.keySet()) {
            stop(uuid);
        }
    }
}
