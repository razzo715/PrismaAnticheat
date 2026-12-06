package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CHECK - VehicleOneHit (0.12.1): a boat or a minecart broken with a burst of hits sent in one client tick
 * (LiquidBounce VehicleOneHit, Exploit category).
 *
 * <h3>What the module does</h3>
 * Read in the 0.37 jar ({@code ModuleVehicleOneHit}) and in 0.41.1: on every attack on a boat (rafts included) or a
 * minecart it sends the attack packet 19 more times, each one followed by a main-hand swing, inside the same
 * client tick (3 more if the client speaks the 1.8 protocol through ViaFabricPlus).
 *
 * <h3>Why it works on Spigot and Paper</h3>
 * {@code VehicleEntity.hurtServer} adds {@code damage * 10} to the vehicle's damage and destroys it above 40;
 * the damage goes down by 1 per server tick. A fist hit is 1 damage, so vanilla needs 5 hits. In vanilla
 * {@code Player.attack} resets the attack strength after every hit, so the extra hits of the same tick would
 * be worth 0.2 each (10 + 19 x 2 = 48: that is why 19). CraftBukkit moved that reset into
 * {@code LivingEntity.hurt}, which a vehicle never reaches: on Bukkit servers every one of the 20 hits is worth the
 * full 10. One click, one broken vehicle.
 *
 * <h3>What vanilla can do</h3>
 * {@code Minecraft.handleKeybinds} runs {@code while (keyAttack.consumeClick()) startAttack()} once per tick, with
 * the crosshair target computed once per tick: every click queued since the previous tick becomes a hit on the
 * same entity. So several hits in one tick are legit, but only as many as the clicks the player made in the time
 * since the previous tick. Normally that is 1-2 (3 for drag clicking); after a client freeze of T ms the
 * clicks of the whole freeze land in the first tick that runs.
 *
 * <h3>A - more hits on a vehicle in one tick than clicks could fit</h3>
 * Hits on vehicles between two tick ends are counted. The client time they had to accumulate in is measured as
 * the time from the previous tick end's arrival to the first hit of this tick, plus {@code slackMs}. It flags when
 * the count exceeds both {@code minAttacks} and {@code 1 + time / minClickMs} (10 ms = 100 clicks per second,
 * above any human). LiquidBounce at normal ticks: 20 hits in ~50 ms, allowed 11. A real 1 s freeze: 100+ allowed.
 * The only way for an honest player to look like it is a network stall that delivers the previous tick late and
 * this one on time, during a client freeze, while clicking: the buffer (alert on the second case) covers it.
 *
 * <h3>Mitigation</h3>
 * Independently of the flag, hits on vehicles beyond {@code cancelAbove} in the same tick are cancelled at the
 * packet (default 1: every click deals what one vanilla click deals). An honest fast clicker only breaks the
 * vehicle a little slower; the module is left with one normal hit per click. After the alert all hits are
 * cancelled for {@code hitCancelMs}.
 *
 * Only clients with the tick end (1.21.2+), not Bedrock (Geyser writes the packets), not 1.8 clients (the 1.8
 * mode of the module sends only 3 extra hits, too few to tell from queued clicks without the tick boundary).
 * Vehicles are known from the SPAWN_ENTITY packets sent to this client. Creative is judged too: the module sends
 * its burst there as well, and vanilla has the same click rules.
 *
 * THREADING: everything on the player's Netty thread, except the spawn/destroy sets (concurrent).
 */
public final class VehicleOneHitCheck extends Check {

    /** Safety cap: a client never has this many vehicles at once. */
    private static final int MAX_VEHICLES = 4096;

    /** The ids of the boats, rafts and minecarts the client has (spawn minus destroy). */
    private final Set<Integer> vehicles = ConcurrentHashMap.newKeySet();

    /** Arrival time of the last tick end (0 = none yet). */
    private long tickEndAt;
    /** The tick the counters below belong to. */
    private long countTick = Long.MIN_VALUE;
    /** Hits on vehicles in {@link #countTick}. */
    private int count;
    /** Hits allowed in {@link #countTick} by the time the clicks had. */
    private int allowed;
    /** Gap measured at the first hit of the tick, ms. */
    private long gapMs;
    /** {@link #countTick} has already been judged as a case. */
    private boolean caseThisTick;

    public VehicleOneHitCheck(PlayerData data) {
        super(data, "Combat", "vehicleonehit");
    }

    private boolean judged() {
        return isEnabled() && data.supportsTickEnd() && !data.isBedrockClient() && !data.isLegacyCombatClient();
    }

    /** True for the entity types the module targets: boats (rafts and chest boats too) and every minecart. */
    public static boolean isVehicleType(String key) {
        if (key == null) {
            return false;
        }
        String k = key.toLowerCase(Locale.ROOT);
        return k.contains("boat") || k.contains("raft") || k.contains("minecart");
    }

    // =====================================================================
    //  Entities sent to the client (Netty thread, outgoing packets)
    // =====================================================================

    /** SPAWN_ENTITY sent: {@code typeKey} is the registry name ("oak_boat", "chest_minecart"...). */
    public void onEntitySpawn(int id, String typeKey) {
        if (isVehicleType(typeKey)) {
            if (vehicles.size() >= MAX_VEHICLES) {
                vehicles.clear();
            }
            vehicles.add(id);
        } else {
            vehicles.remove(id); // a reused id is no longer a vehicle
        }
    }

    /** DESTROY_ENTITIES sent. */
    public void onEntityDestroy(int[] ids) {
        if (ids == null) {
            return;
        }
        for (int id : ids) {
            vehicles.remove(id);
        }
    }

    /** Respawn, world change or join: the client drops all its entities and receives them again. */
    public void onRespawn() {
        vehicles.clear();
    }

    public boolean isVehicle(int id) {
        return vehicles.contains(id);
    }

    // =====================================================================
    //  Client packets (Netty thread)
    // =====================================================================

    /**
     * INTERACT_ENTITY ATTACK.
     *
     * @return true if this hit must be cancelled (beyond {@code cancelAbove} on a vehicle in this tick)
     */
    public boolean onAttackPacket(int id) {
        if (!vehicles.contains(id) || !judged()) {
            return false;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        long tick = data.getClientTick();
        if (tick != countTick) {
            countTick = tick;
            count = 0;
            caseThisTick = false;
            gapMs = tickEndAt == 0L ? Long.MAX_VALUE / 4 : Math.max(0L, now - tickEndAt);
            allowed = allowedHits(gapMs, setting("slackMs", 50.0), setting("minClickMs", 10.0));
        }
        count++;
        int threshold = Math.max((int) setting("minAttacks", 8.0), allowed);
        if (count > threshold && !caseThisTick) {
            caseThisTick = true;
            increaseBuffer(1.0, setting("maxBuffer", 1.0), "A: " + count
                    + dev.prisma.ac.gui.Lang.t(" colpi a un veicolo nello stesso tick (", " hits on a vehicle in the same tick (")
                    + (gapMs > 100_000L ? "?" : Long.toString(gapMs))
                    + dev.prisma.ac.gui.Lang.t(" ms dal tick prima: al massimo ", " ms since the previous tick: at most ")
                    + threshold + dev.prisma.ac.gui.Lang.t(" click)", " clicks)"));
        }
        int cancelAbove = (int) setting("cancelAbove", 1.0);
        return cancelAbove > 0 && count > cancelAbove;
    }

    /** How many hits the clicks of {@code gapMs} (+ slack) can produce: one per {@code minClickMs}, plus the first. */
    public static int allowedHits(long gapMs, double slackMs, double minClickMs) {
        double time = Math.max(0.0, gapMs + Math.max(0.0, slackMs));
        double perClick = Math.max(1.0, minClickMs);
        return (int) Math.min(100_000.0, 1.0 + Math.floor(time / perClick));
    }

    /** End of the client's tick {@code tick} (before the counter advances). */
    public void onTickEnd(long tick) {
        tickEndAt = dev.prisma.ac.util.Clock.millis();
        if (tick == countTick && count > 0 && !caseThisTick && judged()) {
            decreaseBuffer(setting("reward", 0.05));
        }
    }

    /** Bench and /prisma info: hits on vehicles counted in the last tick that had some. */
    public int lastTickCount() {
        return count;
    }
}
