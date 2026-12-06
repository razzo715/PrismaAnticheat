package dev.prisma.ac.listener;

import dev.prisma.ac.data.HeldValue;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.prediction.MovementPredictor;
import dev.prisma.ac.util.Clock;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Openable;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The world sampler, MAIN THREAD.
 *
 * <h3>The problem it solves</h3>
 * Movement packets are judged on the Netty thread as soon as they arrive, but
 * the world can only be read by the main thread. Before, ONE position was sampled,
 * the one the server had already accepted: it is always 1-3 ticks behind
 * the judged packet. On landing, on ladders, at the edge of the water
 * the sample described a point where the player no longer was, and it
 * was the common cause of fly and simulation false positives.
 *
 * Now TWO positions are sampled every tick: the one accepted by the server and
 * the last one received from Netty. For exemptions the union applies (it is enough
 * that one of the two is in water), and every special condition is saved as an
 * instant: the engine considers it active for a short window afterwards.
 *
 * <h3>The bounding box, not the center</h3>
 * Water, cobwebs, powder snow, bushes and honey act if they touch the
 * player's BOUNDING BOX, not the block under the center. Someone falling next to
 * a cobweb was slowed down by vanilla but not by the anticheat: "falling
 * too slowly", i.e. flying. Same goes for blocks with water
 * inside (slabs, stairs, flooded fences), which previously were not water.
 *
 * <h3>Support, with the real shapes</h3>
 * "There is something under the feet" is now decided with the collision boxes of the
 * blocks within 5 cm below the player's soles, plus the entities one can
 * stand on (boats, shulkers, happy ghasts), which are reported separately:
 * they move, so there the engine stays silent. Before, a non-passable block
 * 10 cm below the center was enough, and one could hover 40 cm above
 * a slab while counting as "supported".
 */
public final class WorldSampler {

    /** How far below the soles support is searched for. */
    private static final double SUPPORT_DEPTH = 0.05;

    private final Map<UUID, Holds> holds = new ConcurrentHashMap<>();

    /** Held values per player (see {@link HeldValue}). */
    private static final class Holds {
        final HeldValue speed = new HeldValue(0.1, true);
        final HeldValue speedMin = new HeldValue(0.1, false);
        final HeldValue sneak = new HeldValue(0.3, true);
        final HeldValue jump = new HeldValue(0.42, true);
        final HeldValue gravityMin = new HeldValue(0.08, false);
        final HeldValue gravityMax = new HeldValue(0.08, true);
        final HeldValue step = new HeldValue(0.6, true);
        final HeldValue range = new HeldValue(4.5, true);
        final HeldValue jumpBoost = new HeldValue(0.0, true);
        final HeldValue entityRange = new HeldValue(3.0, true);
        // 0.12: reach and margin of the held item (spear), recent maximum
        final HeldValue itemReach = new HeldValue(0.0, true);
        final HeldValue itemReachMargin = new HeldValue(0.0, true);
        final HeldValue scale = new HeldValue(1.0, true);
        // 0.12.1 (physics phase 2): Depth Strider and movement efficiency, recent minimum and maximum
        final HeldValue waterEffMin = new HeldValue(0.0, false);
        final HeldValue waterEffMax = new HeldValue(0.0, true);
        final HeldValue moveEffMin = new HeldValue(0.0, false);
        final HeldValue moveEffMax = new HeldValue(0.0, true);
        // 0.12.1 (26.2+): the movement attributes that 1.21.11 does not have
        final HeldValue frictionModMin = new HeldValue(1.0, false);
        final HeldValue frictionModMax = new HeldValue(1.0, true);
        final HeldValue airDragModMin = new HeldValue(1.0, false);
        final HeldValue airDragModMax = new HeldValue(1.0, true);
        final HeldValue bouncinessMin = new HeldValue(0.0, false);
        final HeldValue bouncinessMax = new HeldValue(0.0, true);
        // 0.12.1: slowdown of held items (use_effects) -> last time seen
        final Map<Float, Long> useSeen = new java.util.HashMap<>();
        long lastCanFlyAt;
        // the weather as last sampled, how many server ticks it has held and when it settled (0 = not yet)
        boolean weatherStorm;
        boolean weatherPlayer;
        UUID weatherWorld;
        int weatherTicks;
        long weatherSettledAt;
        // the snapshot center of the last tick (the movement a Riptide snapshot grows along)
        double[] lastCenter;
    }

    public void forget(UUID uuid) {
        holds.remove(uuid);
    }

    // =====================================================================
    //  every tick
    // =====================================================================

    public void sampleTick(Player player, PlayerData data) {
        MovementContext c = data.getContext();
        World world = player.getWorld();
        // fast or slow lava (how hard a lava current pushes), read here on the main thread.
        c.fastLava = fastLava(world);
        long now = Clock.millis();
        Location loc = player.getLocation();
        BoundingBox bb = player.getBoundingBox();
        double width = bb.getWidthX();
        double height = bb.getHeight();
        boolean leatherBoots = wearing(player.getInventory().getBoots(), "LEATHER_BOOTS");

        // Positions to look at: the one accepted by the server, and ALL those
        // received from Netty since the last sample (with their instant).
        //
        // v8: only positions with the surrounding chunks ALREADY loaded. getBlockAt on
        // an unloaded chunk loads it synchronously on the main thread, and
        // a position made up by a client (or just past the border
        // during a teleport) could cost one chunk load per tick.
        java.util.List<double[]> positions = new java.util.ArrayList<>(4);
        if (areaLoaded(world, loc.getX(), loc.getZ())) {
            positions.add(new double[]{loc.getX(), loc.getY(), loc.getZ(), now});
        }
        for (double[] p : data.drainRecentPositions()) {
            if (distanceSq(p, loc) < 64.0 && areaLoaded(world, p[0], p[2])) {
                positions.add(p);
            }
        }
        double[] pkt = data.getPacketPosition();
        if (pkt != null && distanceSq(pkt, loc) < 64.0 && areaLoaded(world, pkt[0], pkt[2])) {
            positions.add(new double[]{pkt[0], pkt[1], pkt[2], now});
        }
        if (positions.isEmpty()) {
            return;
        }

        boolean blockSupport = false;
        boolean entitySupport = false;
        boolean softSupport = false;
        long supportedAt = 0L;
        Scan scan = new Scan();
        double frictionMin = Double.MAX_VALUE;
        double frictionMax = 0.0;
        boolean ceiling = false;
        boolean wall = false;
        String below = "";

        for (int i = 0; i < positions.size(); i++) {
            double[] p = positions.get(i);
            int support = support(world, p[0], p[1], p[2], width, leatherBoots);
            if (support != SUPPORT_NONE) {
                // The support applies to the INSTANT at which that position
                // arrived: it is the after-the-fact corroboration that the engine
                // compares with the moment of the claim.
                supportedAt = Math.max(supportedAt, (long) p[3]);
            }
            blockSupport |= support == SUPPORT_BLOCK;
            entitySupport |= support == SUPPORT_ENTITY;
            softSupport |= support == SUPPORT_SOFT;
            scanBody(world, p[0], p[1], p[2], width, height, scan);
            scanBelow(world, p[0], p[1], p[2], width, scan);
            double[] friction = friction(world, p[0], p[1], p[2], width);
            frictionMin = Math.min(frictionMin, friction[0]);
            frictionMax = Math.max(frictionMax, friction[1]);
            ceiling |= hasCeiling(world, p[0], p[1], p[2], width, height);
            wall |= touchingWall(world, p[0], p[1], p[2], width, height);
            if (i == 0) {
                below = blockNameAt(world, p[0], p[1] - 0.1, p[2]);
            }
        }

        boolean supported = blockSupport || softSupport || entitySupport;
        // On top of a boat or a shulker you are really supported: the client
        // claims ground and is right. The engine stays silent (they move), but
        // nobody must appear suspended in the void.
        c.supportedByBlock = supported;
        if (supported && supportedAt > c.lastSupportedAt) {
            c.lastSupportedAt = supportedAt;
        }
        if (entitySupport && !blockSupport) {
            c.lastEntitySupportAt = now;
        }
        if (softSupport) {
            c.lastSoftSupportAt = now;
        }
        c.frictionMin = frictionMin == Double.MAX_VALUE ? 0.6 : frictionMin;
        c.frictionMax = frictionMax == 0.0 ? 0.6 : frictionMax;
        c.blockBelowName = below;
        c.waterBelow = scan.waterBelow;
        // crawling (the SWIMMING pose with no liquid in the box) apart from the other low poses; every
        // tick, with the liquids of the box just scanned
        org.bukkit.entity.Pose pose = player.getPose();
        boolean crawl = pose == org.bukkit.entity.Pose.SWIMMING && !scan.water && !scan.lava;
        if (crawl != c.crawling) {
            c.crawling = crawl;
            c.crawlChangedAt = now;
        }
        c.lowPose = pose != org.bukkit.entity.Pose.STANDING && pose != org.bukkit.entity.Pose.SNEAKING && !crawl;
        // the Riptide spin (box 0.6 x 0.6), for the exact engine's spin try
        c.spinPose = pose == org.bukkit.entity.Pose.SPIN_ATTACK;
        // the exact engine judges swimming itself; it still skips gliding, sleeping and the others
        c.lowPoseNotSwimming = c.lowPose && pose != org.bukkit.entity.Pose.SWIMMING;
        boolean swimming = player.isSwimming();
        if (swimming != c.serverSwimming || c.serverSwimChangedAt == 0L) {
            c.serverSwimming = swimming;
            c.serverSwimChangedAt = now;
        }
        // Levitation (with its amplifier, kept within 0..255 by the server) and Slow Falling, every tick,
        // for the exact engine
        PotionEffect levitation = player.getPotionEffect(PotionEffectType.LEVITATION);
        c.sampleVerticalEffects(levitation == null ? -1 : Math.max(0, Math.min(255, levitation.getAmplifier())),
                player.hasPotionEffect(PotionEffectType.SLOW_FALLING),
                levitation == null ? -1 : levitation.getDuration(), now); // -1 = endless
        if (scan.water) {
            c.lastWaterAt = now;
        }
        if (scan.lava) {
            c.lastLavaAt = now;
        }
        if (scan.climbable) {
            c.lastClimbableAt = now;
        }
        if (scan.web) {
            c.lastWebAt = now;
        }
        if (scan.powderSnow) {
            c.lastPowderSnowAt = now;
        }
        if (scan.berryBush) {
            c.lastBerryBushAt = now;
        }
        if (scan.bubble) {
            c.lastBubbleAt = now;
        }
        if (scan.honey) {
            c.lastHoneyAt = now;
        }
        if (scan.bounce) {
            c.lastBounceAt = now;
        }
        if (scan.geyser) {
            c.lastGeyserAt = now;
        }
        if (scan.soul) {
            c.lastSoulSandAt = now;
        }
        // The "instant" flags remain for the checks that already read them.
        c.inWeb = scan.web;
        c.inPowderSnow = scan.powderSnow;
        c.inBubbleColumn = scan.bubble;
        c.inBerryBush = scan.berryBush;
        if (ceiling) {
            c.ceilingAt = now;
        }
        if (wall) {
            c.lastWallAt = now;
        }
        c.sampledAt = now;
        // 0.12.1: the block snapshot for the exact engine, around the last position received (the
        // next one the Netty thread will judge starts from there)
        double[] center = pkt != null && distanceSq(pkt, loc) < 64.0 && areaLoaded(world, pkt[0], pkt[2])
                ? pkt : new double[]{loc.getX(), loc.getY(), loc.getZ()};
        // the Riptide launch (tridents, weather, rain columns, entities the spin bounces off); a player
        // who can launch gets a snapshot grown along the look, only with riptidephysics on
        boolean riptideWide = sampleRiptide(player, c, world, center, bb, now)
                && data.getExactEngine().riptideModel();
        Holds h = holds.computeIfAbsent(player.getUniqueId(), k -> new Holds());
        double[] last = h.lastCenter;
        h.lastCenter = center.clone();
        if (riptideWide) {
            double moveX = last != null ? center[0] - last[0] : 0.0;
            double moveY = last != null ? center[1] - last[1] : 0.0;
            double moveZ = last != null ? center[2] - last[2] : 0.0;
            // a teleport is not a movement
            boolean moved = moveX * moveX + moveY * moveY + moveZ * moveZ < 64.0;
            data.setCollisionSnapshot(dev.prisma.ac.physics.CollisionSnapshot.buildRiptide(
                    new dev.prisma.ac.physics.BukkitBlocks(world), center[0], center[1], center[2], loc.getYaw(),
                    loc.getPitch(), moved ? moveX : 0.0, moved ? moveY : 0.0, moved ? moveZ : 0.0, now,
                    data.getCollisionSnapshot()));
        } else {
            data.setCollisionSnapshot(dev.prisma.ac.physics.CollisionSnapshot.build(
                    new dev.prisma.ac.physics.BukkitBlocks(world), center[0], center[1], center[2], now,
                    data.getCollisionSnapshot()));
        }
        // 0.12.1: packets are silent (lag building up): the map of special blocks for the burst that will arrive
        dev.prisma.ac.data.NearbySpecials.maintain(c, data.millisSinceMove(), loc.getX(), loc.getY(), loc.getZ(),
                now, (x, y, z) -> specialCell(world, x, y, z));
    }

    /** how far around the player's box a living entity counts for the spin bounce. */
    private static final double SPIN_BOUNCE_REACH = 8.0;

    /**
     * what the exact engine needs to judge a Riptide launch: the tridents in the two hands, the weather
     * and the rain columns around the player, and the living entities the spin can bounce off. The columns and the
     * entities are read only for a player who holds a Riptide trident (or spins), the columns only in a storm and on
     * loaded chunks. True when the player spins or can launch now (in water, just out of it, or in any weather), so
     * the snapshot must reach the launch.
     */
    private boolean sampleRiptide(Player player, MovementContext c, World world, double[] center, BoundingBox bb,
                                  long now) {
        Holds h = holds.computeIfAbsent(player.getUniqueId(), k -> new Holds());
        MovementContext.RiptideHands hands;
        try {
            org.bukkit.inventory.PlayerInventory inv = player.getInventory();
            ItemStack main = inv.getItemInMainHand();
            ItemStack off = inv.getItemInOffHand();
            boolean mainTrident = main != null && main.getType() == Material.TRIDENT;
            boolean offTrident = off != null && off.getType() == Material.TRIDENT;
            hands = c.riptideHands.next(mainTrident, mainTrident ? riptideForce(main) : 0.0F,
                    mainTrident && nextDamageBreaks(main), offTrident, offTrident ? riptideForce(off) : 0.0F,
                    offTrident && nextDamageBreaks(off), now);
        } catch (Throwable unknown) {
            // in doubt every launch stays out of the model
            hands = c.riptideHands.next(true, Float.NaN, true, true, Float.NaN, true, now);
        }
        c.riptideHands = hands;
        // the weather: the server moves the rain level by 0.01 a tick, so after SETTLE_TICKS of the same weather it
        // is 0 or 1 (a tick here is a server tick, whatever the TPS)
        boolean storm = world.hasStorm();
        boolean playerWeather = player.getPlayerWeather() != null;
        UUID worldId = world.getUID();
        if (storm != h.weatherStorm || playerWeather != h.weatherPlayer || !worldId.equals(h.weatherWorld)) {
            h.weatherStorm = storm;
            h.weatherPlayer = playerWeather;
            h.weatherWorld = worldId;
            h.weatherTicks = 0;
            h.weatherSettledAt = 0L;
        } else if (h.weatherTicks < MovementContext.RainGrid.SETTLE_TICKS) {
            h.weatherTicks++;
        }
        if (h.weatherTicks >= MovementContext.RainGrid.SETTLE_TICKS && h.weatherSettledAt == 0L) {
            h.weatherSettledAt = now;
        }
        int cx = floor(center[0]);
        int cz = floor(center[2]);
        int[] tops = null;
        if (storm && !playerWeather && hands.mayLaunch()) {
            int size = MovementContext.RainGrid.SIZE;
            tops = new int[size * size];
            for (int dx = 0; dx < size; dx++) {
                for (int dz = 0; dz < size; dz++) {
                    int x = cx - MovementContext.RainGrid.HALF + dx;
                    int z = cz - MovementContext.RainGrid.HALF + dz;
                    // getHighestBlockYAt loads the chunk: only loaded ones
                    tops[dx * size + dz] = world.isChunkLoaded(x >> 4, z >> 4)
                            ? world.getHighestBlockYAt(x, z, org.bukkit.HeightMap.MOTION_BLOCKING)
                            : MovementContext.RainGrid.UNKNOWN;
                }
            }
        }
        c.rain = MovementContext.RainGrid.sample(c.rain, storm, playerWeather, h.weatherSettledAt, cx, cz, tops, now);
        if (hands.mayLaunch() || c.riptiding || c.spinPose) {
            BoundingBox around = bb.clone().expand(SPIN_BOUNCE_REACH);
            if (!world.getNearbyEntities(around,
                    e -> e instanceof org.bukkit.entity.LivingEntity && !e.equals(player)).isEmpty()) {
                c.livingNearAt = now;
            }
        }
        return c.riptiding || c.spinPose || hands.mayLaunch()
                && (storm || playerWeather || c.inWater || MovementContext.recent(c.lastWaterAt, 1000L));
    }

    /**
     * the push of a trident's Riptide (see {@link dev.prisma.ac.physics.RiptideForce}): NaN when unknown,
     * also when the trident has an enchantment of another namespace (a datapack one may push too).
     */
    private static float riptideForce(ItemStack trident) {
        try {
            for (org.bukkit.enchantments.Enchantment e : trident.getEnchantments().keySet()) {
                if (!org.bukkit.NamespacedKey.MINECRAFT.equals(e.getKey().getNamespace())) {
                    return Float.NaN;
                }
            }
            return dev.prisma.ac.physics.RiptideForce.force(
                    trident.getEnchantmentLevel(org.bukkit.enchantments.Enchantment.RIPTIDE));
        } catch (Throwable unknown) {
            return Float.NaN;
        }
    }

    /** the next damage breaks the trident (then the client does not launch); true in doubt. */
    private static boolean nextDamageBreaks(ItemStack trident) {
        try {
            org.bukkit.inventory.meta.ItemMeta meta = trident.getItemMeta();
            if (meta == null || meta.isUnbreakable() || !(meta instanceof org.bukkit.inventory.meta.Damageable)) {
                return false;
            }
            org.bukkit.inventory.meta.Damageable damage = (org.bukkit.inventory.meta.Damageable) meta;
            int max = damage.hasMaxDamage() ? damage.getMaxDamage() : trident.getType().getMaxDurability();
            return max > 0 && damage.getDamage() >= max - 1;
        } catch (Throwable unknown) {
            return true;
        }
    }

    /** Materials that can contain water (slabs, stairs, fences...), computed once per material. */
    /** 0.12.1: the Lunge level, -1 if the server cannot tell (then it is allowed). */
    private static int lungeLevel(org.bukkit.inventory.ItemStack hand) {
        try {
            return hand.getEnchantmentLevel(org.bukkit.enchantments.Enchantment.LUNGE);
        } catch (Throwable older) {
            return -1;
        }
    }

    private static final Map<Material, Boolean> WATERLOGGABLE = new java.util.concurrent.ConcurrentHashMap<>();

    /** 0.12.1: a special block for {@link dev.prisma.ac.data.NearbySpecials}, without loading chunks. */
    static boolean specialCell(World world, int x, int y, int z) {
        if (y < world.getMinHeight() || y >= world.getMaxHeight() || !world.isChunkLoaded(x >> 4, z >> 4)) {
            return false;
        }
        Material type = world.getType(x, y, z);
        if (type.isAir()) {
            return false;
        }
        if (dev.prisma.ac.data.NearbySpecials.specialName(type.name())) {
            return true;
        }
        if (!WATERLOGGABLE.computeIfAbsent(type, m -> {
            try {
                return m.isBlock() && m.createBlockData() instanceof Waterlogged;
            } catch (Throwable unknown) {
                return false;
            }
        })) {
            return false;
        }
        BlockData blockData = world.getBlockData(x, y, z);
        return blockData instanceof Waterlogged && ((Waterlogged) blockData).isWaterlogged();
    }

    // =====================================================================
    //  every 2 ticks: attributes, effects, state
    // =====================================================================

    public void sampleSlow(Player player, PlayerData data) {
        MovementContext c = data.getContext();
        long now = Clock.millis();
        Holds h = holds.computeIfAbsent(player.getUniqueId(), k -> new Holds());
        long hold = Math.max(0, data.getTransactionPing()) + 300L;
        // 0.12.1: the movement values that get worse are held until the client confirms the packet that carried
        // the change (StateSync), not a fixed ping + 300 ms; reach and items keep the time hold
        dev.prisma.ac.data.StateSync sync = data.getStateSync();
        dev.prisma.ac.data.TransactionTracker tx = data.getTransactions();
        HeldValue.Confirm confirm = changedAt -> sync.status(changedAt, tx.ackedSeq(), tx.isWorking());

        double walkSpeed = speedWithoutSprint(player.getAttribute(Attribute.MOVEMENT_SPEED), 0.1);
        h.speed.update(walkSpeed, hold, confirm);
        h.speedMin.update(walkSpeed, hold, confirm);
        h.sneak.update(value(player.getAttribute(Attribute.SNEAKING_SPEED), 0.3), hold, confirm);
        h.jump.update(value(player.getAttribute(Attribute.JUMP_STRENGTH), 0.42), hold, confirm);
        double gravity = value(player.getAttribute(Attribute.GRAVITY), 0.08);
        h.gravityMin.update(gravity, hold, confirm);
        h.gravityMax.update(gravity, hold, confirm);
        h.step.update(value(player.getAttribute(Attribute.STEP_HEIGHT), 0.6), hold, confirm);
        h.range.update(value(player.getAttribute(Attribute.BLOCK_INTERACTION_RANGE), 4.5), hold);
        h.jumpBoost.update(amplifier(player, PotionEffectType.JUMP_BOOST), hold, confirm);

        c.attrSpeed = h.speed.get(hold);
        c.attrSpeedMin = h.speedMin.get(hold);
        c.attrSneak = h.sneak.get(hold);
        c.attrJump = h.jump.get(hold);
        c.attrGravityMin = h.gravityMin.get(hold);
        c.attrGravityMax = h.gravityMax.get(hold);
        c.attrStep = h.step.get(hold);
        c.attrBlockRange = h.range.get(hold);
        h.scale.update(value(player.getAttribute(Attribute.SCALE), 1.0), hold, confirm);
        c.attrScale = h.scale.get(hold);
        // 0.12.1 (physics phase 2): water (Depth Strider), souls (Soul Speed), powder snow
        double waterEff = value(player.getAttribute(Attribute.WATER_MOVEMENT_EFFICIENCY), 0.0);
        double moveEff = value(player.getAttribute(Attribute.MOVEMENT_EFFICIENCY), 0.0);
        h.waterEffMin.update(waterEff, hold, confirm);
        h.waterEffMax.update(waterEff, hold, confirm);
        h.moveEffMin.update(moveEff, hold, confirm);
        h.moveEffMax.update(moveEff, hold, confirm);
        c.attrWaterEffMin = h.waterEffMin.get(hold);
        c.attrWaterEffMax = h.waterEffMax.get(hold);
        c.attrMoveEffMin = h.moveEffMin.get(hold);
        c.attrMoveEffMax = h.moveEffMax.get(hold);
        // 0.12.1 (26.2+): friction and air drag modifiers, bounciness. The jar is built against 1.21.11, where these
        // attributes do not exist: they are looked up by key (null there, and the vanilla values apply)
        double frictionMod = value(attributeInstance(player, FRICTION_MODIFIER), 1.0);
        double airDragMod = value(attributeInstance(player, AIR_DRAG_MODIFIER), 1.0);
        double bounciness = value(attributeInstance(player, BOUNCINESS), 0.0);
        h.frictionModMin.update(frictionMod, hold, confirm);
        h.frictionModMax.update(frictionMod, hold, confirm);
        h.airDragModMin.update(airDragMod, hold, confirm);
        h.airDragModMax.update(airDragMod, hold, confirm);
        h.bouncinessMin.update(bounciness, hold, confirm);
        h.bouncinessMax.update(bounciness, hold, confirm);
        c.attrFrictionModMin = h.frictionModMin.get(hold);
        c.attrFrictionModMax = h.frictionModMax.get(hold);
        c.attrAirDragModMin = h.airDragModMin.get(hold);
        c.attrAirDragModMax = h.airDragModMax.get(hold);
        c.attrBouncinessMin = h.bouncinessMin.get(hold);
        c.attrBouncinessMax = h.bouncinessMax.get(hold);
        org.bukkit.inventory.ItemStack boots = player.getInventory().getBoots();
        c.leatherBoots = boots != null && boots.getType() == org.bukkit.Material.LEATHER_BOOTS;
        c.soulSpeed = boots != null && boots.getEnchantmentLevel(org.bukkit.enchantments.Enchantment.SOUL_SPEED) > 0;
        // v8.2: reach and attack charge (triggerbot). The attack
        // speed changes with the held item: it is always read fresh.
        // v9.3: the recent maximum (the client sees changes half a ping later).
        h.entityRange.update(value(player.getAttribute(Attribute.ENTITY_INTERACTION_RANGE), 3.0), hold);
        c.attrEntityRange = h.entityRange.get(hold);
        c.attrAttackSpeed = value(player.getAttribute(Attribute.ATTACK_SPEED), 4.0);
        c.attrAttackDamage = value(player.getAttribute(Attribute.ATTACK_DAMAGE), 1.0);
        c.attrAttackKnockback = value(player.getAttribute(Attribute.ATTACK_KNOCKBACK), 0.0);
        try {
            org.bukkit.inventory.ItemStack hand = player.getInventory().getItemInMainHand();
            c.heldKnockbackLevel = hand == null ? 0
                    : hand.getEnchantmentLevel(org.bukkit.enchantments.Enchantment.KNOCKBACK);
            c.heldSpear = hand != null && hand.getType().name().endsWith("SPEAR");
            if (c.heldSpear) {
                c.heldSpearLunge = lungeLevel(hand) != 0;
                c.spearSeenAt = dev.prisma.ac.util.Clock.millis();
            } else {
                c.heldSpearLunge = false;
            }
            // 0.12: the real reach of the item (attack_range component, on
            // Spigot the vanilla values of the spear) instead of "do not judge"
            double[] reach = dev.prisma.ac.compat.ItemReach.of(hand);
            h.itemReach.update(reach == null ? 0.0 : reach[0], hold);
            h.itemReachMargin.update(reach == null ? 0.0 : reach[1], hold);
            c.itemReach = h.itemReach.get(hold);
            c.itemReachMargin = h.itemReachMargin.get(hold);
            String type = hand == null ? "AIR" : hand.getType().name();
            if (!type.equals(c.heldItemType)) {
                c.heldItemType = type;
                c.heldItemChangedAt = now;
            }
        } catch (Throwable unknown) {
            c.heldKnockbackLevel = 0;
        }
        // 0.12.1: how much the items in both hands slow down while being used (use_effects), the different values
        // seen in the last pings + 300 ms (the client switches item before the server knows)
        try {
            org.bukkit.inventory.PlayerInventory inv = player.getInventory();
            h.useSeen.put(dev.prisma.ac.compat.ItemUseSpeed.of(inv.getItemInMainHand()), now);
            h.useSeen.put(dev.prisma.ac.compat.ItemUseSpeed.of(inv.getItemInOffHand()), now);
        } catch (Throwable unknown) {
            h.useSeen.put(dev.prisma.ac.compat.ItemUseSpeed.VANILLA, now);
        }
        h.useSeen.values().removeIf(at -> now - at > hold);
        float[] speeds = new float[h.useSeen.size()];
        int n = 0;
        for (Float speed : h.useSeen.keySet()) {
            speeds[n++] = speed;
        }
        java.util.Arrays.sort(speeds);
        if (!java.util.Arrays.equals(speeds, c.useSpeeds)) {
            c.useSpeeds = speeds;
        }
        c.jumpBoostAmplifier = (int) Math.round(h.jumpBoost.get(hold));
        c.attributesKnown = true;

        if (player.hasPotionEffect(PotionEffectType.LEVITATION)) {
            c.lastLevitationAt = now;
        }
        if (player.hasPotionEffect(PotionEffectType.SLOW_FALLING)) {
            c.lastSlowFallingAt = now;
        }
        c.blind = player.hasPotionEffect(PotionEffectType.BLINDNESS);
        int food = player.getFoodLevel();
        c.foodLevel = food;
        if (food <= 6) {
            if (c.lowFoodSince == 0L) {
                c.lowFoodSince = now;
            }
        } else {
            c.lowFoodSince = 0L;
        }
        c.elytraWorn = canGlide(player);
        // which hotbar slots hold an axe (autoweapon)
        int axes = 0;
        for (int slot = 0; slot < 9; slot++) {
            org.bukkit.inventory.ItemStack item = player.getInventory().getItem(slot);
            if (item != null && item.getType().name().endsWith("_AXE")) {
                axes |= 1 << slot;
            }
        }
        c.hotbarAxes = axes;
        if (c.elytraWorn) {
            c.lastElytraWornAt = now;
        }
        if (player.isGliding()) {
            c.lastGlideAt = now;
        }
        GameMode mode = player.getGameMode();
        c.creative = mode == GameMode.CREATIVE || mode == GameMode.SPECTATOR;
        boolean canFly = player.getAllowFlight() || player.isFlying() || c.creative;
        if (canFly) {
            h.lastCanFlyAt = now;
            data.markCouldFly(now);
        }
    }

    // =====================================================================
    //  pieces
    // =====================================================================

    private static final int SUPPORT_NONE = 0;
    private static final int SUPPORT_BLOCK = 1;
    private static final int SUPPORT_ENTITY = 2;
    private static final int SUPPORT_SOFT = 3;

    /**
     * What supports the player at the given position: blocks (real collision
     * boxes), "soft" supports (scaffolding from above, powder
     * snow with leather boots) or entities.
     */
    static int support(World world, double x, double y, double z, double width, boolean leatherBoots) {
        // 0.12.1: 1e-7 like vanilla's canFallAtLeast (it was 1e-3). Crouched on the edge the client stays
        // standing even with less than 1 mm of block below: with a 1 mm tolerance it looked suspended in the
        // void, and fly and simulation flagged whoever bridges crouched or stops on an edge.
        double half = width / 2.0 - 1.0e-7;
        double minX = x - half;
        double maxX = x + half;
        double minZ = z - half;
        double maxZ = z + half;
        double minY = y - SUPPORT_DEPTH;
        double maxY = y + 1.0e-3;
        int x0 = floor(minX);
        int x1 = floor(maxX);
        int z0 = floor(minZ);
        int z1 = floor(maxZ);
        // One more level below: fences, walls and gates are 1.5 tall.
        int y0 = floor(minY) - 1;
        int y1 = floor(maxY);
        boolean soft = false;
        for (int bx = x0; bx <= x1; bx++) {
            for (int bz = z0; bz <= z1; bz++) {
                for (int by = y0; by <= y1; by++) {
                    Block block = world.getBlockAt(bx, by, bz);
                    Material type = block.getType();
                    if (type.isAir()) {
                        continue;
                    }
                    String name = type.name();
                    if (name.equals("SCAFFOLDING") || (leatherBoots && name.equals("POWDER_SNOW"))) {
                        double top = by + 1.0;
                        if (top >= minY && top <= maxY + 1.0e-3) {
                            soft = true;
                        }
                        continue;
                    }
                    for (BoundingBox box : block.getCollisionShape().getBoundingBoxes()) {
                        if (box.getMinX() + bx < maxX && box.getMaxX() + bx > minX
                                && box.getMinY() + by < maxY && box.getMaxY() + by > minY
                                && box.getMinZ() + bz < maxZ && box.getMaxZ() + bz > minZ) {
                            return SUPPORT_BLOCK;
                        }
                    }
                }
            }
        }
        if (soft) {
            return SUPPORT_SOFT;
        }
        // No block but something solid: an entity (boat, shulker...).
        // v8.1: on Spigot without hasCollisionsIn the solid entities are checked.
        if (dev.prisma.ac.compat.Compat.hasCollisions(world, new BoundingBox(minX, minY, minZ, maxX, maxY, maxZ))) {
            return SUPPORT_ENTITY;
        }
        return SUPPORT_NONE;
    }

    /** Result of the bounding box scan. */
    static final class Scan {
        boolean water;
        boolean lava;
        boolean climbable;
        boolean web;
        boolean powderSnow;
        boolean berryBush;
        boolean bubble;
        boolean honey;
        boolean bounce;
        boolean soul;
        boolean waterBelow;
        boolean geyser;
    }

    /** 0.12.1 (26.2+): the server has geysers (potent sulfur); false on 1.21.11, where the scan is skipped. */
    private static final boolean GEYSERS = Material.matchMaterial("POTENT_SULFUR") != null;

    /**
     * 0.12.1 (26.2): is there a geyser under this column? It launches whoever is in the open column above it (air,
     * water, blocks without collision, up to 24 blocks: 6 per water source, at most 4). Walks down from the feet
     * through passable blocks: on a normal floor it is one block.
     */
    private static boolean geyserBelow(World world, int bx, double y, int bz) {
        int top = floor(y);
        for (int by = top; by >= top - 25; by--) {
            Block block = world.getBlockAt(bx, by, bz);
            if (block.getType().name().equals("POTENT_SULFUR")) {
                return true;
            }
            if (!block.isPassable()) {
                return false;
            }
        }
        return false;
    }

    /** All blocks inside the player bounding box (slightly shrunk, like vanilla). */
    static void scanBody(World world, double x, double y, double z, double width, double height, Scan scan) {
        double half = width / 2.0 - 0.001;
        int x0 = floor(x - half);
        int x1 = floor(x + half);
        int y0 = floor(y + 0.001);
        int y1 = floor(y + height - 0.001);
        int z0 = floor(z - half);
        int z1 = floor(z + half);
        for (int bx = x0; bx <= x1; bx++) {
            for (int by = y0; by <= y1; by++) {
                for (int bz = z0; bz <= z1; bz++) {
                    Block block = world.getBlockAt(bx, by, bz);
                    Material type = block.getType();
                    if (type.isAir()) {
                        continue;
                    }
                    String name = type.name();
                    switch (name) {
                        case "WATER":
                        case "KELP":
                        case "KELP_PLANT":
                        case "SEAGRASS":
                        case "TALL_SEAGRASS":
                            scan.water = true;
                            break;
                        case "BUBBLE_COLUMN":
                            scan.water = true;
                            scan.bubble = true;
                            break;
                        case "LAVA":
                            scan.lava = true;
                            break;
                        case "COBWEB":
                            scan.web = true;
                            break;
                        case "POWDER_SNOW":
                            scan.powderSnow = true;
                            break;
                        case "SWEET_BERRY_BUSH":
                            scan.berryBush = true;
                            break;
                        case "HONEY_BLOCK":
                            scan.honey = true;
                            break;
                        default:
                            BlockData blockData = block.getBlockData();
                            if (blockData instanceof Waterlogged && ((Waterlogged) blockData).isWaterlogged()) {
                                scan.water = true;
                            }
                            break;
                    }
                }
            }
        }
        // Ladders and vines: vanilla looks at the FEET block.
        Block feet = world.getBlockAt(floor(x), floor(y), floor(z));
        String feetName = feet.getType().name();
        if (isClimbable(feetName)) {
            scan.climbable = true;
        } else if (feetName.contains("TRAPDOOR")) {
            BlockData blockData = feet.getBlockData();
            boolean open = blockData instanceof Openable && ((Openable) blockData).isOpen();
            if (open && world.getBlockAt(floor(x), floor(y) - 1, floor(z)).getType().name().equals("LADDER")) {
                scan.climbable = true;
            }
        }
    }

    /** Under the feet: bounce (slime, bed, honey), soul sand, water. */
    static void scanBelow(World world, double x, double y, double z, double width, Scan scan) {
        double half = width / 2.0 - 0.001;
        double[] offsets = {-half, half};
        for (double dx : offsets) {
            for (double dz : offsets) {
                int bx = floor(x + dx);
                int bz = floor(z + dz);
                if (GEYSERS && geyserBelow(world, bx, y - 0.001, bz)) {
                    scan.geyser = true;
                }
                for (double dy : new double[]{0.2, 0.5}) {
                    String name = world.getBlockAt(bx, floor(y - dy), bz).getType().name();
                    if (name.equals("SLIME_BLOCK") || name.endsWith("_BED") || name.equals("HONEY_BLOCK")
                            || name.equals("SHELF_MUSHROOM")) {
                        scan.bounce = true;
                    }
                    if (name.equals("SOUL_SAND") || name.equals("SOUL_SOIL")) {
                        scan.soul = true;
                    }
                }
                Block waterBlock = world.getBlockAt(bx, floor(y - 0.1), bz);
                String name = waterBlock.getType().name();
                if (name.equals("WATER") || name.equals("BUBBLE_COLUMN")) {
                    scan.waterBelow = true;
                }
            }
        }
    }

    /**
     * Min/max friction of the block that governs movement: vanilla reads it
     * half a block below the feet, under the block that supports them (which can
     * be any of those under the bounding box).
     */
    static double[] friction(World world, double x, double y, double z, double width) {
        double half = width / 2.0 - 0.001;
        double min = Double.MAX_VALUE;
        double max = 0.0;
        int by = floor(y - 0.500001);
        double[][] points = {{0, 0}, {-half, -half}, {-half, half}, {half, -half}, {half, half}};
        for (double[] o : points) {
            String name = world.getBlockAt(floor(x + o[0]), by, floor(z + o[1])).getType().name();
            double f = MovementPredictor.frictionOf(name);
            min = Math.min(min, f);
            max = Math.max(max, f);
        }
        return new double[]{min, max};
    }

    /** Something above the head within reach of a jump. */
    static boolean hasCeiling(World world, double x, double y, double z, double width, double height) {
        double half = width / 2.0 - 1.0e-3;
        return dev.prisma.ac.compat.Compat.hasCollisions(world, new BoundingBox(x - half, y + height, z - half,
                x + half, y + height + 1.3, z + half));
    }

    /** A wall in contact (within 6 cm) in any of the four directions. */
    static boolean touchingWall(World world, double x, double y, double z, double width, double height) {
        double half = width / 2.0;
        double reach = 0.06;
        return dev.prisma.ac.compat.Compat.hasCollisions(world, new BoundingBox(x + half, y + 0.01, z - half + 0.01,
                x + half + reach, y + height - 0.01, z + half - 0.01))
                || dev.prisma.ac.compat.Compat.hasCollisions(world, new BoundingBox(x - half - reach, y + 0.01,
                z - half + 0.01, x - half, y + height - 0.01, z + half - 0.01))
                || dev.prisma.ac.compat.Compat.hasCollisions(world, new BoundingBox(x - half + 0.01, y + 0.01,
                z + half, x + half - 0.01, y + height - 0.01, z + half + reach))
                || dev.prisma.ac.compat.Compat.hasCollisions(world, new BoundingBox(x - half + 0.01, y + 0.01,
                z - half - reach, x + half - 0.01, y + height - 0.01, z - half));
    }

    private static boolean isClimbable(String name) {
        return name.equals("LADDER") || name.equals("VINE") || name.equals("SCAFFOLDING")
                || name.startsWith("CAVE_VINES") || name.startsWith("TWISTING_VINES")
                || name.startsWith("WEEPING_VINES");
    }

    private static String blockNameAt(World world, double x, double y, double z) {
        return world.getBlockAt(floor(x), floor(y), floor(z)).getType().name();
    }

    /** Are the chunks under a 2-block area around (x, z) already loaded? */
    static boolean areaLoaded(World world, double x, double z) {
        int cx0 = floor(x - 2.0) >> 4;
        int cx1 = floor(x + 2.0) >> 4;
        int cz0 = floor(z - 2.0) >> 4;
        int cz1 = floor(z + 2.0) >> 4;
        for (int cx = cx0; cx <= cx1; cx++) {
            for (int cz = cz0; cz <= cz1; cz++) {
                if (!world.isChunkLoaded(cx, cz)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * v8: can it glide? Since 1.21.2 elytra are not needed: any worn item
     * with the "glider" component is enough. v8.1: without the Paper API (the
     * 0.8.0 did not start on Spigot because of this), see {@link dev.prisma.ac.compat.Compat#canGlide}.
     */
    static boolean canGlide(Player player) {
        for (ItemStack item : player.getInventory().getArmorContents()) {
            if (dev.prisma.ac.compat.Compat.canGlide(item)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 1 when lava in this world is fast (the Nether's 0.007 current push), 0 when it is slow (0.0023333),
     * -1 when it cannot be told: the engine then leaves lava currents out of model. Paper 1.21.11 and 26.3 answer
     * {@code isUltraWarm()} with fast_lava AND water_evaporates (1.21.11 also asks for the lava dripstone particle),
     * so true always means fast lava, while false is only trusted in the Overworld and the End: a Nether or a custom
     * dimension that is not ultra warm could still have fast lava.
     */
    static int fastLava(World world) {
        if (world == null) return -1;
        World.Environment env = world.getEnvironment();
        boolean plain = env == World.Environment.NORMAL || env == World.Environment.THE_END;
        try {
            return world.isUltraWarm() ? 1 : plain ? 0 : -1;
        } catch (NoSuchMethodError | UnsupportedOperationException missing) {
            return env == World.Environment.NETHER ? 1 : plain ? 0 : -1;
        }
    }

    private static boolean wearing(ItemStack item, String material) {
        return item != null && item.getType() != null && item.getType().name().equals(material);
    }

    private static int floor(double v) {
        return (int) Math.floor(v);
    }

    static double distanceSq(double[] p, Location loc) {
        double dx = p[0] - loc.getX();
        double dy = p[1] - loc.getY();
        double dz = p[2] - loc.getZ();
        return dx * dx + dy * dy + dz * dz;
    }

    private static double value(AttributeInstance instance, double fallback) {
        return instance == null ? fallback : instance.getValue();
    }

    /** 0.12.1: attributes looked up by key (26.2+ only); null on servers that do not have them. */
    private static final Attribute FRICTION_MODIFIER = attributeByKey("friction_modifier");
    private static final Attribute AIR_DRAG_MODIFIER = attributeByKey("air_drag_modifier");
    private static final Attribute BOUNCINESS = attributeByKey("bounciness");

    private static Attribute attributeByKey(String key) {
        try {
            return org.bukkit.Registry.ATTRIBUTE.get(org.bukkit.NamespacedKey.minecraft(key));
        } catch (Throwable missing) {
            return null; // no registry (bench) or an API without this attribute
        }
    }

    private static AttributeInstance attributeInstance(Player player, Attribute attribute) {
        return attribute == null ? null : player.getAttribute(attribute);
    }

    /**
     * MOVEMENT_SPEED recomputed WITHOUT the sprint modifier: the
     * engine applies sprint on its own, according to the packets, which arrive
     * before Bukkit notices.
     */
    static double speedWithoutSprint(AttributeInstance instance, double fallback) {
        if (instance == null) {
            return fallback;
        }
        double base = instance.getBaseValue();
        double add = 0.0;
        double scalar = 0.0;
        double multiply = 1.0;
        for (AttributeModifier modifier : instance.getModifiers()) {
            if (isSprintModifier(modifier)) {
                continue;
            }
            switch (modifier.getOperation()) {
                case ADD_NUMBER:
                    add += modifier.getAmount();
                    break;
                case ADD_SCALAR:
                    scalar += modifier.getAmount();
                    break;
                case MULTIPLY_SCALAR_1:
                    multiply *= 1.0 + modifier.getAmount();
                    break;
                default:
                    break;
            }
        }
        double first = base + add;
        double value = (first + first * scalar) * multiply;
        return Math.max(0.0, value);
    }

    private static boolean isSprintModifier(AttributeModifier modifier) {
        try {
            if (modifier.getKey() != null && "sprinting".equals(modifier.getKey().getKey())) {
                return true;
            }
        } catch (Throwable ignored) {
            // old API
        }
        String name = modifier.getName();
        return name != null && name.toLowerCase(java.util.Locale.ROOT).contains("sprint");
    }

    private static double amplifier(Player player, PotionEffectType type) {
        PotionEffect effect = player.getPotionEffect(type);
        return effect == null ? 0.0 : effect.getAmplifier() + 1.0;
    }
}
