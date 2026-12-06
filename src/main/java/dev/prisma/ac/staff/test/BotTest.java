package dev.prisma.ac.staff.test;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.player.TextureProperty;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.player.UserProfile;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityAnimation;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityHeadLook;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMoveAndRotation;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityPositionSync;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUpdateAttributes;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.data.PlayerData;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 0.12: "aura bot" test. A fake player, visible ONLY to the client of the
 * player under test, circles behind them for a few seconds. A human
 * does not see it and does not aim at it; a killaura hits it. The hits are
 * judged by the {@code aurabot} check (see AuraBotCheck); this class moves
 * the bot and writes the report at the end.
 *
 * <h3>The bot</h3>
 * <ul>
 *   <li><b>name and skin</b> ({@code copyName}): 3 (0.12.1, default) =
 *       the whole IDENTITY (UUID, name, skin, ping, game mode) of a real
 *       FAR-AWAY player whom the client knows from the list but has never seen
 *       nearby: to an "anti bot" it is a real player in every respect (see below);
 *       if there is none, an invented, unique name. 1 = name and skin of the
 *       nearest player, 2 = of a random one (with a new UUID: the
 *       "Duplicate" option of LiquidBounce's AntiBot recognizes them), 0 = an
 *       invented name. Never the player's own name, never a vanished staff
 *       member, never a teammate;</li>
 *   <li><b>id</b> taken from the server's real counter: it does not collide with
 *       any real entity and does not look like a fake id;</li>
 *   <li><b>invisible</b> ({@code invisible: 1}) and out of the tab list;</li>
 *   <li><b>position</b>: ABOVE THE BACK OF THE HEAD, {@code height} blocks above
 *       the feet (3.1) and half a block behind, a block and a half from the eyes.
 *       To put it under the crosshair a human has to look up almost
 *       80 degrees AND backwards, which a neck cannot do; an aura that
 *       picks the nearest target always finds it. The server places it where
 *       the back of the head and the view will be when the client draws it (one
 *       ping and 3 ticks later): it anticipates the player's rotation and step.
 *       On the bench:
 *       <ul>
 *         <li>the bot "behind the shoulders" chasing the view got hit
 *             by players spinning on the spot while clicking (with ping it lags
 *             behind and passes under the crosshair);</li>
 *         <li>at 2.6 above the feet the eyes of a jumping player (up to 2.87)
 *             entered its box, which the client sees late:
 *             vanilla hits the entity its eyes are in. At 3.1 they do not,
 *             not even when running up stairs;</li>
 *       </ul>
 *       Above there must be air up to 7 blocks from the feet: anyone digging
 *       upwards (reach 4.5 from the eyes) never finds the bot in front of the
 *       block;</li>
 *   <li><b>fallback</b> if there is a ceiling above: behind the shoulders (yaw +
 *       180), at {@code distance} blocks, circling around the player (at
 *       most 30 degrees per tick) without cutting through the middle, never in
 *       front. In that case only the hits outside the crosshair count
 *       (AuraBotCheck);</li>
 *   <li>never inside a block or behind a wall;</li>
 *   <li>it looks at the player, swings its arm now and then, and when
 *       hit plays the hit animation, like a real player.</li>
 * </ul>
 *
 * <h3>Against LiquidBounce's AntiBot (0.12.1)</h3>
 * From the 0.40 sources and the bytecode of the 0.37 jar: the killaura skips
 * whatever the AntiBot considers a bot. The bot passes all its checks:
 * <ul>
 *   <li>LiteralNPC, NoGameMode, Horizon, Matrix, IntaveHeavy: there is an entry
 *       in the player list with game mode and ping (with the borrowed identity
 *       it is the real player's entry, with skin);</li>
 *   <li>Duplicate (same name, different UUID): with the borrowed identity
 *       the UUID is the same; otherwise an invented, unique name;</li>
 *   <li>FakeEntityID: the id comes from the server counter, never above
 *       one billion; IllegalPitch: it looks at the player (within 90 degrees);
 *       Name: 3-16 characters, only letters, digits and underscore;</li>
 *   <li>AlwaysInRadius, Age, Swung, Attributes: the bot spawns PARKED
 *       {@code parkHeight} blocks above the player (beyond the option's
 *       maximum of 30), swings its arm, receives the attributes and waits
 *       {@code warmupTicks} ticks (more than Age's default 20) before
 *       arriving above the head; from then on it moves only with movements and
 *       teleports, never recreated (recreating it would reset the AntiBot's
 *       age and memory of it);</li>
 *   <li>InvalidGround: it always moves "in the air", so it does not count;</li>
 *   <li>targets: LiquidBounce by default attacks invisible entities
 *       (Targets: Invisible). Anyone who removes Invisible does not hit it:
 *       redo the test with {@code invisible: 0};</li>
 *   <li>NeedHit (attacks only those already hit by hand) cannot be
 *       bypassed, but it makes the aura useless on new targets.</li>
 * </ul>
 *
 * The movement engine knows that the bot can push the player (entities
 * in contact push, client side): it counts as a real player
 * nearby (PrismaPlugin, nearbyPushers).
 *
 * Everything runs on the MAIN THREAD, except the hit on the bot (Netty thread,
 * see RotationListener).
 */
final class BotTest extends ActiveTest {

    /**
     * How far behind the back of the head the bot above the head sits. Directly
     * above, anyone staring at the sky and clicking had it under the crosshair
     * (bench: 4-8% of tests SOSPETTO); half a block behind it cannot be looked at
     * without bending the head backwards (0 tests). Further back, auras with a
     * 180-degree field of view see it less and less.
     */
    private static final double OVERHEAD_BACK = 0.5;
    /** Degrees per tick at which the bot circles around the player. */
    private static final double ORBIT_STEP = 30.0;
    /** Offsets from the orbit angle to try if the spot is occupied. */
    private static final double[] SIDES = {0.0, 25.0, -25.0, 50.0, -50.0, 75.0, -75.0};
    /** Never further than this from "behind the shoulders". */
    private static final double MAX_FROM_BEHIND = 100.0;
    /** If the id fallback ends up here, far from the real counter. */
    private static final AtomicInteger FALLBACK_ID = new AtomicInteger(0);
    /** Server 1.21.2+: ENTITY_POSITION_SYNC exists and updates the base of relative movements. */
    private static final boolean POSITION_SYNC = positionSync();

    private static boolean positionSync() {
        try {
            return PacketEvents.getAPI().getServerManager().getVersion()
                    .isNewerThanOrEquals(com.github.retrooper.packetevents.manager.server.ServerVersion.V_1_21_2);
        } catch (Throwable unknown) {
            return true;
        }
    }

    private static final String[] NAME_A = {"Dark", "Shadow", "Ice", "Fire", "Pro", "Mr", "Lil", "Real", "Its",
            "The", "Silent", "Crazy", "Epic", "Lucky", "Night", "Sky", "Blue", "Red", "Wild", "Big"};
    private static final String[] NAME_B = {"Wolf", "Gamer", "Blade", "Hunter", "Ninja", "Dragon", "Creeper",
            "Steve", "Marco", "Luca", "Ale", "Fede", "Gio", "Matte", "Simo", "Andre", "Miner", "Tiger", "Fox",
            "Bomber"};

    private final PlayerData data;
    private final long durationMs;
    private final double radius;
    private final double above;
    private final boolean invisible;
    private final int copyName;
    /** 0.12.1: ticks of waiting far away before arriving (AntiBot: Age, Swung, Attributes, AlwaysInRadius). */
    private final int warmupTicks;
    private final double parkHeight;
    /** The player whose identity the bot has (copyName 3), null otherwise. */
    private Player borrowedFrom;
    /** Parking ticks left; 0 = the bot has arrived and the test counts. */
    private int parkedTicks;
    /** When the bot arrived at its spot (earlier hits do not count for "has fought"). */
    private long arrivedAt;
    private AuraBot bot;
    private User user;
    private UUID world;
    private String copiedFrom;
    private double angle;
    /** The last chosen position is above the head (false: fallback behind the shoulders). */
    private boolean overhead = true;
    /** Where the CLIENT has the bot now (sum of the quantized movements). */
    private double bx;
    private double by;
    private double bz;
    private long endsAt;
    private int ticks;
    private int nextSwing;
    /** Average rotation and step (per tick), to anticipate where the player will be. */
    private double yawRate;
    private float lastYaw;
    private double velX;
    private double velZ;
    private double lastX;
    private double lastZ;

    BotTest(PrismaPlugin plugin, Player target, PlayerData data, UUID staff, boolean automatic) {
        super(plugin, target, staff, automatic);
        this.data = data;
        this.durationMs = (long) (Math.max(2.0, Math.min(30.0, value("seconds", 6.0))) * 1000.0);
        this.radius = Math.max(1.2, Math.min(3.0, value("distance", 2.2)));
        this.above = Math.max(2.9, Math.min(4.0, value("height", 3.1)));
        this.invisible = value("invisible", 1.0) >= 0.5;
        this.copyName = (int) Math.round(value("copyName", 3.0));
        this.warmupTicks = (int) Math.max(0.0, Math.min(100.0, value("warmupTicks", 25.0)));
        this.parkHeight = Math.max(34.0, Math.min(64.0, value("parkHeight", 40.0)));
    }

    private double value(String key, double fallback) {
        return plugin.getSettings().getCheckValue("aurabot", key, fallback);
    }

    @Override
    String name() {
        return "bot";
    }

    /** Spawns the bot. @return null if started, otherwise the reason. */
    String launch() {
        GameMode mode = target.getGameMode();
        if (mode == GameMode.CREATIVE || mode == GameMode.SPECTATOR) {
            return dev.prisma.ac.gui.Lang.t("e' in ", "is in ") + mode.name().toLowerCase(java.util.Locale.ROOT);
        }
        if (target.isDead() || target.isInsideVehicle()) {
            return target.isDead() ? dev.prisma.ac.gui.Lang.t("e' morto", "is dead") : dev.prisma.ac.gui.Lang.t("e' su un veicolo", "is in a vehicle");
        }
        if (data.isBedrockClient()) {
            return dev.prisma.ac.gui.Lang.t("gioca da Bedrock (Geyser): il bot non si puo' mandare", "plays from Bedrock (Geyser): the bot cannot be sent");
        }
        if (AuraBot.of(target.getUniqueId()) != null) {
            return dev.prisma.ac.gui.Lang.t("ha gia' un bot addosso", "already has a bot on them");
        }
        user = PacketEvents.getAPI().getPlayerManager().getUser(target);
        if (user == null) {
            return dev.prisma.ac.gui.Lang.t("non e' ancora connesso del tutto", "is not fully connected yet");
        }
        Location loc = target.getLocation();
        world = target.getWorld().getUID();
        angle = loc.getYaw() + 180.0;
        lastYaw = loc.getYaw();
        lastX = loc.getX();
        lastZ = loc.getZ();
        double[] pos = place(loc, angle, loc.getX(), loc.getZ());
        if (pos == null) {
            return dev.prisma.ac.gui.Lang.t("non c'e' posto libero attorno a lui", "has no free space around them");
        }

        // name and skin
        Player copy = null;
        borrowedFrom = copyName >= 3 ? farIdentity() : null;
        if (copyName == 1) {
            copy = nearest();
        }
        if (copy == null && (copyName == 1 || copyName == 2)) {
            copy = randomOnline();
        }
        String botName;
        List<TextureProperty> skin = Collections.emptyList();
        int latency;
        UUID botUuid = UUID.randomUUID();
        if (borrowedFrom != null) {
            // whole identity: the entry in the client's player list already exists (the real one)
            botName = borrowedFrom.getName();
            copiedFrom = borrowedFrom.getName();
            botUuid = borrowedFrom.getUniqueId();
            latency = Math.max(1, borrowedFrom.getPing());
        } else if (copy != null) {
            botName = copy.getName();
            copiedFrom = copy.getName();
            skin = textures(copy);
            latency = Math.max(1, copy.getPing());
        } else {
            botName = inventedName();
            latency = 20 + ThreadLocalRandom.current().nextInt(70);
        }

        bot = new AuraBot(nextEntityId(target.getWorld()), botUuid, botName);
        bot.setBorrowed(borrowedFrom != null);
        AuraBot.register(target.getUniqueId(), bot);
        // 0.12.1: spawns parked far above the player; arrives after warmupTicks (see javadoc)
        parkedTicks = warmupTicks;
        double[] start = parkedTicks > 0 ? new double[]{loc.getX(), loc.getY() + parkHeight, loc.getZ()} : pos;
        spawn(start, skin, latency, parkedTicks > 0);
        if (parkedTicks == 0) {
            arrive();
        }
        nextSwing = 20 + ThreadLocalRandom.current().nextInt(30);
        if (!automatic) {
            report(dev.prisma.ac.gui.Lang.t("&7Prova bot su &f", "&7Bot test on &f") + target.getName() + "&7: bot " + (invisible ? dev.prisma.ac.gui.Lang.t("invisibile ", "(invisible) ") : "")
                    + "&f" + botName + (copiedFrom != null ? dev.prisma.ac.gui.Lang.t(" &8(nome e skin copiati)", " &8(name and skin copied)") : "")
                    + (borrowedFrom != null ? dev.prisma.ac.gui.Lang.t(" &8(identita' di un giocatore lontano)", " &8(identity of a distant player)") : "")
                    + (overhead ? dev.prisma.ac.gui.Lang.t(" &7sopra la sua testa", " &7above their head") : dev.prisma.ac.gui.Lang.t(" &7alle sue spalle (sopra c'e' un soffitto)", " &7behind them (there is a ceiling above)"))
                    + dev.prisma.ac.gui.Lang.t(" per ", " for ") + durationMs / 1000 + " s.");
        }
        return null;
    }

    @Override
    boolean tick(long now) {
        GameMode mode = target.getGameMode();
        if (target.isDead() || mode == GameMode.CREATIVE || mode == GameMode.SPECTATOR
                || target.isInsideVehicle() || !target.getWorld().getUID().equals(world)) {
            abort(dev.prisma.ac.gui.Lang.t("stato cambiato", "state changed"));
            report(dev.prisma.ac.gui.Lang.t("&7Prova bot su &f", "&7Bot test on &f") + target.getName() + dev.prisma.ac.gui.Lang.t(" &7annullata: ", " &7cancelled: ")
                    + (target.isDead() ? dev.prisma.ac.gui.Lang.t("e' morto.", "they died.") : dev.prisma.ac.gui.Lang.t("ha cambiato mondo, modalita' o e' salito su un veicolo.", "they changed world or game mode, or got into a vehicle.")));
            return true;
        }
        String conflict = bot.conflictReason();
        if (conflict == null && borrowedFrom != null) {
            if (!borrowedFrom.isOnline() || borrowedFrom.getGameMode() == GameMode.SPECTATOR) {
                conflict = dev.prisma.ac.gui.Lang.t("il giocatore di cui aveva l'identita' e' uscito o e' in spettatore", "the player whose identity it was using left or is in spectator");
            } else if (borrowedFrom.getWorld().equals(target.getWorld())
                    && horizontal(borrowedFrom.getLocation(), target.getLocation()) < trackingRange() + 24.0) {
                // the server shows a player based on the HORIZONTAL distance (height does not matter)
                conflict = dev.prisma.ac.gui.Lang.t("il giocatore di cui aveva l'identita' si sta avvicinando", "the player whose identity it was using is getting close");
            }
        }
        if (conflict != null) {
            abort(conflict);
            report(dev.prisma.ac.gui.Lang.t("&7Prova bot su &f", "&7Bot test on &f") + target.getName() + dev.prisma.ac.gui.Lang.t(" &7annullata: ", " &7cancelled: ") + conflict + dev.prisma.ac.gui.Lang.t(". Rifalla.", ". Run it again."));
            return true;
        }
        ticks++;
        Location loc = target.getLocation();
        if (parkedTicks > 0) {
            // parked: follows the player from afar, swings its arm once, then arrives
            lastYaw = loc.getYaw();
            lastX = loc.getX();
            lastZ = loc.getZ();
            if (--parkedTicks > 0) {
                teleport(new double[]{loc.getX(), loc.getY() + parkHeight, loc.getZ()}, loc);
                return false;
            }
            angle = loc.getYaw() + 180.0;
            double[] first = place(loc, angle, loc.getX(), loc.getZ());
            if (first == null) {
                abort(dev.prisma.ac.gui.Lang.t("nessun posto libero", "no free space"));
                report(dev.prisma.ac.gui.Lang.t("&7Prova bot su &f", "&7Bot test on &f") + target.getName() + dev.prisma.ac.gui.Lang.t(" &7annullata: non c'era posto libero attorno a lui.", " &7cancelled: there was no free space around them."));
                return true;
            }
            teleport(first, loc);
            arrive();
            return false;
        }
        yawRate = yawRate * 0.5 + AuraBot.wrap(loc.getYaw() - lastYaw) * 0.5;
        lastYaw = loc.getYaw();
        double stepX = loc.getX() - lastX;
        double stepZ = loc.getZ() - lastZ;
        lastX = loc.getX();
        lastZ = loc.getZ();
        if (Math.hypot(stepX, stepZ) > 2.0) {
            velX = 0.0; // teleport: not a step
            velZ = 0.0;
        } else {
            velX = velX * 0.5 + stepX * 0.5;
            velZ = velZ * 0.5 + stepZ * 0.5;
        }
        int ping = Math.max(0, data.getTransactionPing());
        double wanted = AuraBot.leadYaw(loc.getYaw(), yawRate, ping) + 180.0;
        // Above the head it touches nobody: it goes straight where it has to. The fallback
        // at the player's height circles around without cutting through the middle.
        angle = overhead ? wanted : AuraBot.orbitStep(angle, wanted, ORBIT_STEP);
        double[] ahead = AuraBot.leadPosition(loc.getX(), loc.getZ(), velX, velZ, ping);
        double[] pos = place(loc, angle, ahead[0], ahead[1]);
        if (pos != null) {
            move(pos, loc);
        }
        if (--nextSwing <= 0) {
            nextSwing = 20 + ThreadLocalRandom.current().nextInt(40);
            swing();
        }
        if ((ticks & 1) == 0) {
            snapshotOthers();
        }
        int[] counts = data.getAuraBotCheck().counts();
        // Already certain: the less time the bot stays around, the less it gets noticed.
        boolean certain = counts[0] >= 3
                || dev.prisma.ac.check.combat.AuraBotCheck.effectiveEmpty(counts[1], counts[4]) >= 5;
        if (now >= endsAt || certain) {
            finish();
            return true;
        }
        return false;
    }

    @Override
    void abort(String why) {
        despawn();
        data.getAuraBotCheck().endTest();
    }

    private void finish() {
        despawn();
        int[] r = data.getAuraBotCheck().endTest();
        int out = r[0];
        int empty = dev.prisma.ac.check.combat.AuraBotCheck.effectiveEmpty(r[1], r[4]);
        int covered = r[2];
        String who = "&f" + target.getName();
        String verdict;
        int level = dev.prisma.ac.check.combat.AuraBotCheck.verdict(out, empty);
        if (level == 2) {
            verdict = dev.prisma.ac.gui.Lang.t("&c&lSOSPETTO &7Prova bot su ", "&c&lSUSPICIOUS &7Bot test on ") + who + dev.prisma.ac.gui.Lang.t("&7: ha colpito il bot invisibile &c", "&7: hit the invisible bot &c") + (out + empty)
                    + dev.prisma.ac.gui.Lang.t(" &7volte", " &7times") + (out > 0 ? dev.prisma.ac.gui.Lang.t(", anche fuori dal mirino (nessun client vanilla lo fa)", ", even outside the crosshair (no vanilla client does that)") : "");
        } else if (level == 1) {
            verdict = dev.prisma.ac.gui.Lang.t("&6&lDUBBIO &7Prova bot su ", "&6&lDOUBTFUL &7Bot test on ") + who + dev.prisma.ac.gui.Lang.t("&7: ha colpito il bot una volta sola, ripeti la prova", "&7: hit the bot only once, repeat the test");
        } else if (data.getLastAttack() < arrivedAt) {
            verdict = dev.prisma.ac.gui.Lang.t("&7Prova bot su ", "&7Bot test on ") + who + dev.prisma.ac.gui.Lang.t("&7: non ha attaccato nessuno durante la prova ", "&7: did not attack anyone during the test ")
                    + dev.prisma.ac.gui.Lang.t("(un'aura spenta non colpisce): ripetila mentre combatte", "(a disabled aura does not hit): repeat it while they are fighting");
        } else {
            verdict = dev.prisma.ac.gui.Lang.t("&a&lNORMALE &7Prova bot su ", "&a&lNORMAL &7Bot test on ") + who + dev.prisma.ac.gui.Lang.t("&7: ha combattuto senza mai colpire il bot", "&7: fought without ever hitting the bot");
        }
        String numbers = dev.prisma.ac.gui.Lang.t(" &8(fuori dal mirino ", " &8(outside the crosshair ") + out + dev.prisma.ac.gui.Lang.t(", nel vuoto ", ", into empty space ") + r[1]
                + (r[1] > 0 && empty == 0 ? dev.prisma.ac.gui.Lang.t(" ma ", " but ") + r[4] + dev.prisma.ac.gui.Lang.t(" swing a vuoto", " empty swings") : "")
                + dev.prisma.ac.gui.Lang.t(", in mezzo a colpi veri ", ", among real hits ") + covered
                + (r[3] > 0 ? dev.prisma.ac.gui.Lang.t(", non giudicabili ", ", not judgeable ") + r[3] : "") + "; bot " + bot.name()
                + (copiedFrom != null ? dev.prisma.ac.gui.Lang.t(" copiato", " copied") : "") + ")";
        report(verdict + numbers);
    }

    // ------------------------------------------------------------------
    //  Packets
    // ------------------------------------------------------------------

    private void spawn(double[] pos, List<TextureProperty> skin, int latency, boolean parked) {
        if (!bot.borrowed()) {
            UserProfile profile = new UserProfile(bot.uuid(), bot.name(), new ArrayList<>(skin));
            WrapperPlayServerPlayerInfoUpdate.PlayerInfo info = new WrapperPlayServerPlayerInfoUpdate.PlayerInfo(
                    profile, false, latency, com.github.retrooper.packetevents.protocol.player.GameMode.SURVIVAL,
                    null, null);
            user.sendPacketSilently(new WrapperPlayServerPlayerInfoUpdate(EnumSet.of(
                    WrapperPlayServerPlayerInfoUpdate.Action.ADD_PLAYER,
                    WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_GAME_MODE,
                    WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LISTED,
                    WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LATENCY), info));
        }
        spawnEntity(pos, parked);
        // 0.12.1: like a real player that just appeared: attributes (AntiBot "Attributes") and an arm swing
        // (AntiBot "Swung"), while it is still far away
        try {
            List<WrapperPlayServerUpdateAttributes.Property> attributes = new ArrayList<>();
            attributes.add(new WrapperPlayServerUpdateAttributes.Property(
                    com.github.retrooper.packetevents.protocol.attribute.Attributes.MOVEMENT_SPEED, 0.1,
                    Collections.emptyList()));
            user.sendPacketSilently(new WrapperPlayServerUpdateAttributes(bot.entityId(), attributes));
        } catch (Throwable unsupported) {
            // version without the packet: nothing
        }
        swing();
        if (parked) {
            // AntiBot "Critted": a critical already taken. The sparks are 40 blocks above, nobody sees them
            try {
                user.sendPacketSilently(new WrapperPlayServerEntityAnimation(bot.entityId(),
                        WrapperPlayServerEntityAnimation.EntityAnimationType.CRITICAL_HIT));
            } catch (IllegalStateException noId) {
                // a version without that animation: the bot goes without it
            }
        }
    }

    /**
     * The bot's arm swing: the entity animation up to 26.2; from 26.3 the swing has its own packet
     * (PacketEvents 2.14: WrapperPlayServerSwingAnimation, built by reflection since the plugin is compiled against
     * 2.12.1). Nothing if neither works: a missing swing never stops the test.
     */
    private void swing() {
        try {
            user.sendPacketSilently(new WrapperPlayServerEntityAnimation(bot.entityId(),
                    WrapperPlayServerEntityAnimation.EntityAnimationType.SWING_MAIN_ARM));
            return;
        } catch (IllegalStateException noId) {
            // 26.3+: the animation packet no longer carries the swing
        }
        try {
            String base = "com.github.retrooper.packetevents.";
            Class<?> type = Class.forName(base + "protocol.component.builtin.item.ItemSwingAnimation$Type");
            Class<?> animation = Class.forName(base + "protocol.component.builtin.item.ItemSwingAnimation");
            Object whack = type.getField("WHACK").get(null);
            Object swing = animation.getConstructor(type, int.class).newInstance(whack, 6);
            Class<?> wrapper = Class.forName(base + "wrapper.play.server.WrapperPlayServerSwingAnimation");
            Object packet = wrapper.getConstructor(int.class,
                    com.github.retrooper.packetevents.protocol.player.InteractionHand.class, animation)
                    .newInstance(bot.entityId(), com.github.retrooper.packetevents.protocol.player.InteractionHand.MAIN_HAND,
                            swing);
            user.sendPacketSilently((com.github.retrooper.packetevents.wrapper.PacketWrapper<?>) packet);
        } catch (Throwable unavailable) {
            // neither packet: no swing
        }
    }

    /** 0.12.1: the test starts when the bot has arrived at its spot. */
    private void arrive() {
        data.getAuraBotCheck().beginTest();
        arrivedAt = dev.prisma.ac.util.Clock.millis();
        endsAt = arrivedAt + durationMs;
    }

    /** 0.12.1: absolute move WITHOUT recreating the entity (the AntiBot remembers its age, arm, attributes). */
    private void teleport(double[] pos, Location loc) {
        float[] look = lookAt(pos, loc);
        bx = pos[0];
        by = pos[1];
        bz = pos[2];
        if (POSITION_SYNC) {
            // 1.21.2+: TELEPORT does not update the base to which the client adds relative movements (the bot
            // would stay where it was parked); the position sync does
            user.sendPacketSilently(new WrapperPlayServerEntityPositionSync(bot.entityId(),
                    new com.github.retrooper.packetevents.protocol.entity.EntityPositionData(new Vector3d(bx, by, bz),
                            new Vector3d(0.0, 0.0, 0.0), look[0], look[1]), false));
        } else {
            user.sendPacketSilently(new WrapperPlayServerEntityTeleport(bot.entityId(), new Vector3d(bx, by, bz),
                    look[0], look[1], false));
        }
        user.sendPacketSilently(new WrapperPlayServerEntityHeadLook(bot.entityId(), look[0]));
        if (parkedTicks <= 0) {
            bot.recordSent(bx, by, bz, look[0], dev.prisma.ac.util.Clock.millis(), overhead);
        }
    }

    private void spawnEntity(double[] pos, boolean parked) {
        Location loc = target.getLocation();
        float[] look = lookAt(pos, loc);
        bx = pos[0];
        by = pos[1];
        bz = pos[2];
        user.sendPacketSilently(new WrapperPlayServerSpawnEntity(bot.entityId(), Optional.of(bot.uuid()),
                EntityTypes.PLAYER, new Vector3d(bx, by, bz), look[1], look[0], look[0], 0,
                Optional.of(new Vector3d(0.0, 0.0, 0.0))));
        if (invisible) {
            List<EntityData<?>> meta = new ArrayList<>();
            meta.add(new EntityData<>(0, EntityDataTypes.BYTE, (byte) 0x20));
            user.sendPacketSilently(new WrapperPlayServerEntityMetadata(bot.entityId(), meta));
        }
        if (!parked) {
            bot.recordSent(bx, by, bz, look[0], dev.prisma.ac.util.Clock.millis(), overhead);
        }
    }

    private void move(double[] pos, Location loc) {
        long qx = Math.round((pos[0] - bx) * 4096.0);
        long qy = Math.round((pos[1] - by) * 4096.0);
        long qz = Math.round((pos[2] - bz) * 4096.0);
        float[] look = lookAt(pos, loc);
        if (Math.abs(qx) > 32000 || Math.abs(qy) > 32000 || Math.abs(qz) > 32000) {
            // Player teleport: the bot jumps there with an absolute
            // position (a relative movement does not reach that far). 0.12.1:
            // it is no longer recreated: for the AntiBot it would be a new entity.
            teleport(pos, loc);
            return;
        }
        // The client adds up movements in 1/4096 of a block: the position
        // kept here is EXACTLY its own, with no accumulating errors.
        double dx = qx / 4096.0;
        double dy = qy / 4096.0;
        double dz = qz / 4096.0;
        bx += dx;
        by += dy;
        bz += dz;
        user.sendPacketSilently(new WrapperPlayServerEntityRelativeMoveAndRotation(bot.entityId(), dx, dy, dz,
                look[0], look[1], false));
        user.sendPacketSilently(new WrapperPlayServerEntityHeadLook(bot.entityId(), look[0]));
        bot.recordSent(bx, by, bz, look[0], dev.prisma.ac.util.Clock.millis(), overhead);
    }

    private void despawn() {
        if (bot == null) {
            return;
        }
        AuraBot.unregister(target.getUniqueId(), bot);
        if (user != null) {
            try {
                user.sendPacketSilently(new WrapperPlayServerDestroyEntities(bot.entityId()));
                if (!bot.borrowed()) {
                    // the list entry is ours only if it is not a borrowed identity
                    user.sendPacketSilently(new WrapperPlayServerPlayerInfoRemove(bot.uuid()));
                }
            } catch (Throwable ignored) {
                // already disconnected
            }
        }
    }

    /** Yaw and pitch of the bot looking at the player's eyes. */
    private static float[] lookAt(double[] pos, Location loc) {
        double dx = loc.getX() - pos[0];
        double dz = loc.getZ() - pos[2];
        double dy = loc.getY() - pos[1];
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.max(1.0e-6, Math.hypot(dx, dz))));
        return new float[]{yaw, pitch};
    }

    // ------------------------------------------------------------------
    //  Where to put the bot
    // ------------------------------------------------------------------

    /**
     * Above the head if there is room and a clear view; otherwise the first free
     * spot near the orbit angle, never more than 100 degrees away from
     * "behind the shoulders", at 1.5, 0.75 or 0 blocks above the feet (low
     * tunnels). Null if nothing is free (the bot stays where it is).
     */
    private double[] place(Location loc, double orbit, double aheadX, double aheadZ) {
        World w = loc.getWorld();
        if (w == null) {
            return null;
        }
        Location eye = loc.clone().add(0.0, target.getEyeHeight(), 0.0);
        double[] up = AuraBot.at(aheadX, loc.getY(), aheadZ, orbit, OVERHEAD_BACK, above);
        if (airAbove(w, loc) && free(w, up, eye)) {
            overhead = true;
            return up;
        }
        overhead = false;
        double behind = loc.getYaw() + 180.0;
        double[] heights = {1.5, 0.75, 0.0};
        for (double h : heights) {
            for (double side : SIDES) {
                double a = orbit + side;
                if (Math.abs(AuraBot.wrap(a - behind)) > MAX_FROM_BEHIND) {
                    continue;
                }
                double[] pos = AuraBot.at(loc.getX(), loc.getY(), loc.getZ(), a, radius, h);
                if (free(w, pos, eye)) {
                    if (side != 0.0) {
                        angle = a;
                    }
                    return pos;
                }
            }
        }
        return null;
    }

    /** Air above the head up to 7 blocks from the feet (below the bot's box and beyond reach). */
    private static boolean airAbove(World w, Location loc) {
        int minX = (int) Math.floor(loc.getX() - AuraBot.WIDTH / 2.0);
        int maxX = (int) Math.floor(loc.getX() + AuraBot.WIDTH / 2.0);
        int minZ = (int) Math.floor(loc.getZ() - AuraBot.WIDTH / 2.0);
        int maxZ = (int) Math.floor(loc.getZ() + AuraBot.WIDTH / 2.0);
        int from = (int) Math.floor(loc.getY() + 2.0);
        int to = (int) Math.floor(loc.getY() + 6.99);
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int y = from; y <= to; y++) {
                    if (y < w.getMinHeight() || y >= w.getMaxHeight() || !w.getBlockAt(x, y, z).isPassable()) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** Hitbox inside air and a clear view from the eyes to the bot's center. */
    private static boolean free(World w, double[] pos, Location eye) {
        double[] b = AuraBot.box(pos[0], pos[1], pos[2]);
        for (int x = (int) Math.floor(b[0]); x <= (int) Math.floor(b[3]); x++) {
            for (int y = (int) Math.floor(b[1]); y <= (int) Math.floor(b[4]); y++) {
                for (int z = (int) Math.floor(b[2]); z <= (int) Math.floor(b[5]); z++) {
                    if (y < w.getMinHeight() || y >= w.getMaxHeight() || !w.getBlockAt(x, y, z).isPassable()) {
                        return false;
                    }
                }
            }
        }
        Vector to = new Vector(pos[0], pos[1] + AuraBot.HEIGHT / 2.0, pos[2]).subtract(eye.toVector());
        double length = to.length();
        if (length < 1.0e-6) {
            return true;
        }
        return w.rayTraceBlocks(eye, to.normalize(), length, FluidCollisionMode.NEVER, true) == null;
    }

    /** Real mobs and players nearby (widened for the client's delay): "coperto" (covered). */
    private void snapshotOthers() {
        List<double[]> boxes = new ArrayList<>();
        for (Entity e : target.getNearbyEntities(8.0, 6.0, 8.0)) {
            if (!(e instanceof LivingEntity)) {
                continue;
            }
            BoundingBox bb = e.getBoundingBox();
            boxes.add(new double[]{bb.getMinX() - 0.6, bb.getMinY() - 0.6, bb.getMinZ() - 0.6,
                    bb.getMaxX() + 0.6, bb.getMaxY() + 0.6, bb.getMaxZ() + 0.6});
        }
        bot.setOthers(boxes);
    }

    // ------------------------------------------------------------------
    //  Name, skin, id
    // ------------------------------------------------------------------

    private boolean copyable(Player p) {
        return p != target && p.isOnline() && target.canSee(p) && p.getGameMode() != GameMode.SPECTATOR
                && (plugin.getVanish() == null || !plugin.getVanish().isVanished(p.getUniqueId()));
    }

    private Player nearest() {
        Player best = null;
        double bestDistance = Double.MAX_VALUE;
        Location here = target.getLocation();
        for (Player p : target.getWorld().getPlayers()) {
            if (!copyable(p)) {
                continue;
            }
            double d = p.getLocation().distanceSquared(here);
            if (d < bestDistance) {
                bestDistance = d;
                best = p;
            }
        }
        return best;
    }

    private Player randomOnline() {
        List<Player> all = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (copyable(p)) {
                all.add(p);
            }
        }
        return all.isEmpty() ? null : all.get(ThreadLocalRandom.current().nextInt(all.size()));
    }

    /**
     * 0.12.1: a real player whom the client under test knows from the list but does not see: in another world
     * or more than 200 blocks away, never tracked by the client replica, not on a team with them. Null if there
     * is none.
     */
    private Player farIdentity() {
        List<Player> all = new ArrayList<>();
        double far = Math.max(200.0, trackingRange() + 64.0);
        org.bukkit.scoreboard.Team mine = target.getScoreboard().getEntryTeam(target.getName());
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (!copyable(p) || data.getEntityView().isTracked(p.getEntityId())
                    || !BotGuardListener.knows(target.getUniqueId(), p.getUniqueId())) {
                // the client does not know their entry (list hidden per world, plugin reloaded): it would reject it
                continue;
            }
            if (p.getWorld().equals(target.getWorld()) && horizontal(p.getLocation(), target.getLocation()) < far) {
                continue;
            }
            // a name the AntiBot "Name" accepts (3-16, letters, digits, underscore); no Bedrock (".name")
            if (!p.getName().matches("[A-Za-z0-9_]{3,16}")) {
                continue;
            }
            PlayerData theirData = plugin.getDataManager() == null ? null : plugin.getDataManager().get(p.getUniqueId());
            if (theirData != null && theirData.isBedrockClient()) {
                continue;
            }
            // team: same team, or same color (LiquidBounce's Teams compares the name color)
            org.bukkit.scoreboard.Team theirs = target.getScoreboard().getEntryTeam(p.getName());
            if (mine != null && theirs != null && (mine.equals(theirs) || sameColor(mine, theirs))) {
                continue;
            }
            all.add(p);
        }
        return all.isEmpty() ? null : all.get(ThreadLocalRandom.current().nextInt(all.size()));
    }

    @SuppressWarnings("deprecation")
    private static boolean sameColor(org.bukkit.scoreboard.Team a, org.bukkit.scoreboard.Team b) {
        try {
            if (a.getColor() == b.getColor() && a.getColor() != org.bukkit.ChatColor.RESET) {
                return true;
            }
            String pa = org.bukkit.ChatColor.getLastColors(a.getPrefix());
            String pb = org.bukkit.ChatColor.getLastColors(b.getPrefix());
            return !pa.isEmpty() && pa.equals(pb);
        } catch (Throwable unsupported) {
            return false;
        }
    }

    private static double horizontal(Location a, Location b) {
        return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
    }

    /** The player tracking distance (spigot.yml), at least 128. */
    private double trackingRange() {
        int range = plugin.getVisibility() == null ? 128 : plugin.getVisibility().playerTrackingRange();
        return Math.max(128, range);
    }

    private static List<TextureProperty> textures(Player p) {
        try {
            List<TextureProperty> list = io.github.retrooper.packetevents.util.SpigotReflectionUtil.getUserProfile(p);
            return list == null ? Collections.emptyList() : list;
        } catch (Throwable unreadable) {
            return Collections.emptyList(); // default skin
        }
    }

    /** A believable name that belongs to nobody online. */
    static String inventedName() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        for (int attempt = 0; attempt < 20; attempt++) {
            String name = NAME_A[r.nextInt(NAME_A.length)] + NAME_B[r.nextInt(NAME_B.length)];
            int style = r.nextInt(3);
            if (style == 1) {
                name += "_" + (10 + r.nextInt(90));
            } else if (style == 2) {
                name += (2000 + r.nextInt(25));
            }
            if (name.length() <= 16 && Bukkit.getPlayerExact(name) == null) {
                return name;
            }
        }
        return "Player" + (1000 + r.nextInt(9000));
    }

    /** An id from the server's real counter (PacketEvents), otherwise a high one. */
    /**
     * The id from the server's real counter. 0.12.1: the fallback no longer starts at Integer.MAX_VALUE / 2 (over
     * one billion: LiquidBounce's AntiBot "FakeEntityID" discarded it) but just above the highest id in the world.
     */
    private static int nextEntityId(World world) {
        try {
            return io.github.retrooper.packetevents.util.SpigotReflectionUtil.generateEntityId();
        } catch (Throwable unavailable) {
            try {
                // Paper: the real counter even without PacketEvents
                Object unsafe = Bukkit.getUnsafe();
                return (Integer) unsafe.getClass().getMethod("nextEntityId").invoke(unsafe);
            } catch (Throwable notPaper) {
                // a high band that the server counter never reaches, below FakeEntityID's billion
                return 800_000_000 + FALLBACK_ID.getAndIncrement() % 50_000_000;
            }
        }
    }
}
