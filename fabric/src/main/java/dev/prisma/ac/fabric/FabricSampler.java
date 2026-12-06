package dev.prisma.ac.fabric;

import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.EntityHistory;
import dev.prisma.ac.data.HeldValue;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.NearbySpecials;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.prediction.MovementPredictor;
import dev.prisma.ac.util.Clock;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.AttackRange;
import net.minecraft.world.item.component.UseEffects;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The main-thread sampling of the world around each player (the Fabric side of the Bukkit plugin's WorldSampler and
 * of its groundTask / targetTask / syncTask): what the checks on the Netty thread read from MovementContext. The rules
 * are the plugin's, line by line, with Minecraft's own classes instead of Bukkit's: block names are the registry
 * paths in upper case, as Bukkit's Material names.
 */
final class FabricSampler {

    private static final double SUPPORT_DEPTH = 0.05;
    private static final int SUPPORT_NONE = 0;
    private static final int SUPPORT_BLOCK = 1;
    private static final int SUPPORT_ENTITY = 2;
    private static final int SUPPORT_SOFT = 3;

    private final PrismaFabric mod;
    private final EntityHistory entityHistory = new EntityHistory();
    private final Map<UUID, Holds> holds = new ConcurrentHashMap<>();
    private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
    private int syncRuns;

    /** Held values per player (see HeldValue), as in WorldSampler. */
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
        final HeldValue itemReach = new HeldValue(0.0, true);
        final HeldValue itemReachMargin = new HeldValue(0.0, true);
        final HeldValue scale = new HeldValue(1.0, true);
        final HeldValue waterEffMin = new HeldValue(0.0, false);
        final HeldValue waterEffMax = new HeldValue(0.0, true);
        final HeldValue moveEffMin = new HeldValue(0.0, false);
        final HeldValue moveEffMax = new HeldValue(0.0, true);
        final HeldValue frictionModMin = new HeldValue(1.0, false);
        final HeldValue frictionModMax = new HeldValue(1.0, true);
        final HeldValue airDragModMin = new HeldValue(1.0, false);
        final HeldValue airDragModMax = new HeldValue(1.0, true);
        final HeldValue bouncinessMin = new HeldValue(0.0, false);
        final HeldValue bouncinessMax = new HeldValue(0.0, true);
        final Map<Float, Long> useSeen = new java.util.HashMap<>();
        // the weather as last sampled, how many server ticks it has held and when it settled (0 = not yet)
        boolean weatherStorm;
        Object weatherWorld;
        int weatherTicks;
        long weatherSettledAt;
    }

    FabricSampler(PrismaFabric mod) {
        this.mod = mod;
    }

    EntityHistory entityHistory() {
        return entityHistory;
    }

    void forget(UUID uuid) {
        holds.remove(uuid);
    }

    // =====================================================================
    //  the server tick (all players)
    // =====================================================================

    /** End of the server tick: the per-tick work of the plugin's groundTask, plus targetTask and syncTask. */
    void serverTick(MinecraftServer server, long tick) {
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        long nowMs = Clock.millis();
        for (ServerPlayer player : players) {
            AABB box = player.getBoundingBox();
            entityHistory.record(player.getId(), box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
            // who can be the target of an engagement by distance (a player the others see and fight)
            boolean engageable = !player.isSpectator() && !player.isDeadOrDying() && !player.isInvisible()
                    && !mod.isVanished(player.getUUID())
                    && !dev.prisma.ac.compat.Floodgate.isBedrock(player.getUUID());
            ClientEntityView.noteDimensions(player.getId(), box.getXsize(), box.getYsize(), nowMs,
                    !player.isSpectator() && !player.isPassenger(), engageable);
        }
        entityHistory.endTick();
        if (tick % 5 == 0) {
            for (ServerPlayer player : players) {
                for (Entity near : player.level().getEntities(player, player.getBoundingBox().inflate(12.0, 8.0, 12.0))) {
                    if (near instanceof LivingEntity && !(near instanceof ServerPlayer)) {
                        AABB nb = near.getBoundingBox();
                        ClientEntityView.noteMobDimensions(near.getId(), nb.getXsize(), nb.getYsize(), nowMs);
                    }
                }
            }
        }
        if (tick % 200 == 0) {
            ClientEntityView.pruneMobDimensions(nowMs, 60_000L);
            java.util.Set<Integer> online = new java.util.HashSet<>();
            for (ServerPlayer player : players) {
                online.add(player.getId());
            }
            ClientEntityView.DIMENSIONS.keySet().retainAll(online);
        }
        boolean sync = tick % 10 == 0;
        boolean slow = tick % 2 == 0;
        for (ServerPlayer player : players) {
            PlayerData data = mod.dataManager().get(player.getUUID());
            if (data == null) {
                continue;
            }
            try {
                tickPlayer(player, data);
                if (slow) {
                    slowPlayer(player, data);
                }
                if (sync) {
                    syncPlayer(player, data);
                }
            } catch (Throwable error) {
                if (tick % 200 == 0) {
                    mod.logger().log(java.util.logging.Level.FINE, "sample skipped for " + data.getName(), error);
                }
            }
            // one transaction per tick: the timer's clock and the knockback signal
            data.getTransactions().send();
        }
        if (sync) {
            syncRuns++;
        }
    }

    // =====================================================================
    //  every tick, per player
    // =====================================================================

    private void tickPlayer(ServerPlayer player, PlayerData data) {
        MovementContext c = data.getContext();
        try {
            sampleTick(player, data);
        } catch (Throwable error) {
            // a strange block from a mod must not switch off the anticheat: this sample is skipped
            mod.logger().log(java.util.logging.Level.FINE, "sample skipped for " + data.getName(), error);
        }
        c.insideBlock = isInsideBlock(player, c.noclipCells);
        c.portalSince = isInsidePortal(player) ? (c.portalSince != 0L ? c.portalSince : Clock.millis()) : 0L;
        if (c.velocityPending) {
            sampleWalls(player, c, data.getPendingVelocities().maxUngraded());
        }
        dev.prisma.ac.check.world.BreakCheck breaking = data.getBreakCheck();
        if (breaking.isDigging()) {
            int[] target = breaking.getTarget();
            ServerLevel level = player.level();
            if (level.hasChunk(target[0] >> 4, target[2] >> 4)) {
                BlockPos pos = new BlockPos(target[0], target[1], target[2]);
                breaking.sampleDamage(level.getBlockState(pos).getDestroyProgress(player, level, pos));
            }
        }
        sampleVehicle(player, c);
        data.getAutoTotemCheck().tick(new FabricPlayerHandle(player));
    }

    private void sampleTick(ServerPlayer player, PlayerData data) {
        MovementContext c = data.getContext();
        ServerLevel level = player.level();
        // fast or slow lava (how hard a lava current pushes) from the dimension's fast_lava attribute,
        // read here on the server thread.
        c.fastLava = Boolean.TRUE.equals(level.environmentAttributes().getDimensionValue(EnvironmentAttributes.FAST_LAVA)) ? 1 : 0;
        long now = Clock.millis();
        double lx = player.getX();
        double ly = player.getY();
        double lz = player.getZ();
        AABB bb = player.getBoundingBox();
        double width = bb.getXsize();
        double height = bb.getYsize();
        boolean leatherBoots = player.getItemBySlot(EquipmentSlot.FEET).is(Items.LEATHER_BOOTS);

        java.util.List<double[]> positions = new java.util.ArrayList<>(4);
        if (areaLoaded(level, lx, lz)) {
            positions.add(new double[]{lx, ly, lz, now});
        }
        for (double[] p : data.drainRecentPositions()) {
            if (distanceSq(p, lx, ly, lz) < 64.0 && areaLoaded(level, p[0], p[2])) {
                positions.add(p);
            }
        }
        double[] pkt = data.getPacketPosition();
        if (pkt != null && distanceSq(pkt, lx, ly, lz) < 64.0 && areaLoaded(level, pkt[0], pkt[2])) {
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
            int support = support(level, p[0], p[1], p[2], width, leatherBoots);
            if (support != SUPPORT_NONE) {
                supportedAt = Math.max(supportedAt, (long) p[3]);
            }
            blockSupport |= support == SUPPORT_BLOCK;
            entitySupport |= support == SUPPORT_ENTITY;
            softSupport |= support == SUPPORT_SOFT;
            scanBody(level, p[0], p[1], p[2], width, height, scan);
            scanBelow(level, p[0], p[1], p[2], width, scan);
            double[] friction = friction(level, p[0], p[1], p[2], width);
            frictionMin = Math.min(frictionMin, friction[0]);
            frictionMax = Math.max(frictionMax, friction[1]);
            ceiling |= hasCeiling(level, p[0], p[1], p[2], width, height);
            wall |= touchingWall(level, p[0], p[1], p[2], width, height);
            if (i == 0) {
                below = name(level, floor(p[0]), floor(p[1] - 0.1), floor(p[2]));
            }
        }
        boolean supported = blockSupport || softSupport || entitySupport;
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
        // tick, with the liquids of the box just scanned (as the Spigot WorldSampler)
        Pose pose = player.getPose();
        boolean crawl = pose == Pose.SWIMMING && !scan.water && !scan.lava;
        if (crawl != c.crawling) {
            c.crawling = crawl;
            c.crawlChangedAt = now;
        }
        c.lowPose = pose != Pose.STANDING && pose != Pose.CROUCHING && !crawl;
        // the Riptide spin (box 0.6 x 0.6), for the exact engine's spin try
        c.spinPose = pose == Pose.SPIN_ATTACK;
        // the exact engine judges swimming itself; it still skips gliding, sleeping and the others
        c.lowPoseNotSwimming = c.lowPose && pose != Pose.SWIMMING;
        boolean swimming = player.isSwimming();
        if (swimming != c.serverSwimming || c.serverSwimChangedAt == 0L) {
            c.serverSwimming = swimming;
            c.serverSwimChangedAt = now;
        }
        // Levitation (with its amplifier, kept within 0..255 by the server) and Slow Falling, every tick,
        // for the exact engine (as the Spigot WorldSampler)
        MobEffectInstance levitation = player.getEffect(MobEffects.LEVITATION);
        c.sampleVerticalEffects(levitation == null ? -1 : Math.max(0, Math.min(255, levitation.getAmplifier())),
                player.hasEffect(MobEffects.SLOW_FALLING),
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
        double[] center = pkt != null && distanceSq(pkt, lx, ly, lz) < 64.0 && areaLoaded(level, pkt[0], pkt[2])
                ? pkt : new double[]{lx, ly, lz};
        data.setCollisionSnapshot(dev.prisma.ac.physics.CollisionSnapshot.build(new FabricBlocks(level),
                center[0], center[1], center[2], now, data.getCollisionSnapshot()));
        NearbySpecials.maintain(c, data.millisSinceMove(), lx, ly, lz, now, (x, y, z) -> specialCell(level, x, y, z));
        // the Riptide launch (tridents, weather, rain columns, entities the spin bounces off)
        sampleRiptide(player, c, level, center, bb, now);
    }

    /** how far around the player's box a living entity counts for the spin bounce. */
    private static final double SPIN_BOUNCE_REACH = 8.0;

    /**
     * what the exact engine needs to judge a Riptide launch, as the Spigot WorldSampler: the tridents in
     * the two hands, the weather and the rain columns around the player, and the living entities the spin can bounce
     * off. The columns and the entities are read only for a player who holds a Riptide trident (or spins), the
     * columns only while it rains and on loaded chunks.
     */
    private void sampleRiptide(ServerPlayer player, MovementContext c, ServerLevel level, double[] center, AABB bb,
                               long now) {
        Holds h = holds.computeIfAbsent(player.getUUID(), k -> new Holds());
        MovementContext.RiptideHands hands;
        try {
            ItemStack main = player.getMainHandItem();
            ItemStack off = player.getOffhandItem();
            boolean mainTrident = main.is(Items.TRIDENT);
            boolean offTrident = off.is(Items.TRIDENT);
            hands = c.riptideHands.next(mainTrident, mainTrident ? riptideForce(player, main) : 0.0F,
                    mainTrident && nextDamageBreaks(main), offTrident, offTrident ? riptideForce(player, off) : 0.0F,
                    offTrident && nextDamageBreaks(off), now);
        } catch (Throwable unknown) {
            // in doubt every launch stays out of the model
            hands = c.riptideHands.next(true, Float.NaN, true, true, Float.NaN, true, now);
        }
        c.riptideHands = hands;
        // the weather: the server moves the rain level by 0.01 a tick and sends it to the client, so after
        // SETTLE_TICKS of the same Level.isRaining the client has it too (no per-player weather on Fabric)
        boolean storm = level.isRaining();
        Object worldId = level.dimension();
        if (storm != h.weatherStorm || !worldId.equals(h.weatherWorld)) {
            h.weatherStorm = storm;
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
        if (storm && hands.mayLaunch()) {
            int size = MovementContext.RainGrid.SIZE;
            tops = new int[size * size];
            for (int dx = 0; dx < size; dx++) {
                for (int dz = 0; dz < size; dz++) {
                    int x = cx - MovementContext.RainGrid.HALF + dx;
                    int z = cz - MovementContext.RainGrid.HALF + dz;
                    // the highest MOTION_BLOCKING block (Level.getHeight is the first free one above it)
                    tops[dx * size + dz] = level.hasChunk(x >> 4, z >> 4)
                            ? level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, x, z) - 1
                            : MovementContext.RainGrid.UNKNOWN;
                }
            }
        }
        c.rain = MovementContext.RainGrid.sample(c.rain, storm, false, h.weatherSettledAt, cx, cz, tops, now);
        if (hands.mayLaunch() || c.riptiding || c.spinPose) {
            if (!level.getEntities(player, bb.inflate(SPIN_BOUNCE_REACH), e -> e instanceof LivingEntity).isEmpty()) {
                c.livingNearAt = now;
            }
        }
    }

    /**
     * the push of a trident's Riptide (see {@link dev.prisma.ac.physics.RiptideForce}): NaN when unknown,
     * also when the trident has an enchantment of another namespace (a datapack one may push too).
     */
    private static float riptideForce(ServerPlayer player, ItemStack trident) {
        try {
            for (Holder<Enchantment> e : trident.getEnchantments().keySet()) {
                if (!e.getRegisteredName().startsWith("minecraft:")) {
                    return Float.NaN;
                }
            }
            return dev.prisma.ac.physics.RiptideForce.force(enchantment(player, Enchantments.RIPTIDE, trident));
        } catch (Throwable unknown) {
            return Float.NaN;
        }
    }

    /** TridentItem.isTooDamagedToUse (then the client does not launch); true in doubt. */
    private static boolean nextDamageBreaks(ItemStack trident) {
        try {
            return trident.getDamageValue() >= trident.getMaxDamage() - 1;
        } catch (Throwable unknown) {
            return true;
        }
    }

    // =====================================================================
    //  every 2 ticks: flags, context, attributes, target
    // =====================================================================

    private void slowPlayer(ServerPlayer player, PlayerData data) {
        boolean creative = player.isCreative() || player.isSpectator();
        ServerLevel level = player.level();
        boolean feetLiquid = isLiquid(name(level, player.blockPosition()));
        boolean eyesLiquid = isLiquid(name(level, BlockPos.containing(player.getX(), player.getEyeY(), player.getZ())));
        data.updateMovementFlags(player.getAbilities().mayfly || player.getAbilities().flying || creative,
                player.isFallFlying(), feetLiquid || eyesLiquid,
                player.hasEffect(MobEffects.LEVITATION) || player.hasEffect(MobEffects.SLOW_FALLING)
                        || player.hasEffect(MobEffects.JUMP_BOOST),
                player.isSpectator());
        data.setEntityId(player.getId());
        sampleMovementContext(player, data);
        try {
            sampleSlow(player, data);
        } catch (Throwable error) {
            mod.logger().log(java.util.logging.Level.FINE, "attributes not read for " + data.getName(), error);
        }
        if (!data.isInCombat(1000L)) {
            data.clearTarget();
            return;
        }
        int targetId = data.getLastAttackedEntityId();
        if (targetId < 0) {
            return;
        }
        Entity target = level.getEntity(targetId);
        if (target == null || target.distanceToSqr(player) > 8.0 * 8.0 * 3.0) {
            return;
        }
        double dx = target.getX() - player.getX();
        double dy = (target.getY() + target.getBbHeight() * 0.5) - player.getEyeY();
        double dz = target.getZ() - player.getZ();
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) Math.toDegrees(Math.atan2(-dy, Math.sqrt(dx * dx + dz * dz)));
        data.updateTarget(yaw, pitch, 150L);
        data.pushTargetPosition(targetId, target.getX(), target.getY() + target.getBbHeight() * 0.5, target.getZ());
    }

    private void sampleMovementContext(ServerPlayer player, PlayerData data) {
        MovementContext c = data.getContext();
        c.sprinting = player.isSprinting();
        c.sneaking = player.isShiftKeyDown();
        c.usingItem = player.isUsingItem();
        if (!c.usingItem) {
            c.usingSince = 0L;
        } else if (c.usingSince == 0L) {
            c.usingSince = Clock.millis();
        }
        c.riptiding = player.isAutoSpinAttack();
        c.riptideSamples++; // after the flag (RiptideWindow), one writer: this thread
        c.weaving = player.hasEffect(MobEffects.WEAVING);
        ServerLevel level = player.level();
        String feet = name(level, player.blockPosition());
        String eyes = name(level, BlockPos.containing(player.getX(), player.getEyeY(), player.getZ()));
        c.inWater = feet.contains("WATER") || eyes.contains("WATER");
        c.onClimbable = feet.contains("LADDER") || feet.contains("VINE") || feet.contains("SCAFFOLDING")
                || feet.contains("TWISTING") || feet.contains("WEEPING");
        c.onIce = feet.contains("ICE")
                || name(level, BlockPos.containing(player.getX(), player.getY() - 0.500001, player.getZ())).contains("ICE");
        c.speedAmplifier = amplifier(player, MobEffects.SPEED);
        c.slownessAmplifier = amplifier(player, MobEffects.SLOWNESS);
        c.jumpBoostAmplifier = amplifier(player, MobEffects.JUMP_BOOST);
        c.dolphinsGrace = player.hasEffect(MobEffects.DOLPHINS_GRACE);
        c.depthStrider = enchantment(player, Enchantments.DEPTH_STRIDER, player.getItemBySlot(EquipmentSlot.FEET));
        c.swiftSneak = enchantment(player, Enchantments.SWIFT_SNEAK, player.getItemBySlot(EquipmentSlot.LEGS));
        int pushers = 0;
        int hard = 0;
        for (Entity nearby : level.getEntities(player, player.getBoundingBox().inflate(1.0, 1.5, 1.0))) {
            String kind = PrismaFabric.bukkitTypeName(nearby);
            if (nearby instanceof LivingEntity || kind.contains("BOAT") || kind.contains("RAFT")
                    || kind.contains("MINECART")) {
                pushers++;
                if (kind.contains("BOAT") || kind.contains("RAFT") || kind.equals("SHULKER")
                        || kind.equals("HAPPY_GHAST")) {
                    hard++;
                }
            }
        }
        c.nearbyPushers = pushers;
        c.nearbyHardColliders = hard;
    }

    private void sampleSlow(ServerPlayer player, PlayerData data) {
        MovementContext c = data.getContext();
        long now = Clock.millis();
        Holds h = holds.computeIfAbsent(player.getUUID(), k -> new Holds());
        long hold = Math.max(0, data.getTransactionPing()) + 300L;
        dev.prisma.ac.data.StateSync sync = data.getStateSync();
        dev.prisma.ac.data.TransactionTracker tx = data.getTransactions();
        HeldValue.Confirm confirm = changedAt -> sync.status(changedAt, tx.ackedSeq(), tx.isWorking());

        double walkSpeed = speedWithoutSprint(player.getAttribute(Attributes.MOVEMENT_SPEED), 0.1);
        h.speed.update(walkSpeed, hold, confirm);
        h.speedMin.update(walkSpeed, hold, confirm);
        h.sneak.update(value(player, Attributes.SNEAKING_SPEED, 0.3), hold, confirm);
        h.jump.update(value(player, Attributes.JUMP_STRENGTH, 0.42), hold, confirm);
        double gravity = value(player, Attributes.GRAVITY, 0.08);
        h.gravityMin.update(gravity, hold, confirm);
        h.gravityMax.update(gravity, hold, confirm);
        h.step.update(value(player, Attributes.STEP_HEIGHT, 0.6), hold, confirm);
        h.range.update(value(player, Attributes.BLOCK_INTERACTION_RANGE, 4.5), hold);
        h.jumpBoost.update(amplifier(player, MobEffects.JUMP_BOOST), hold, confirm);
        c.attrSpeed = h.speed.get(hold);
        c.attrSpeedMin = h.speedMin.get(hold);
        c.attrSneak = h.sneak.get(hold);
        c.attrJump = h.jump.get(hold);
        c.attrGravityMin = h.gravityMin.get(hold);
        c.attrGravityMax = h.gravityMax.get(hold);
        c.attrStep = h.step.get(hold);
        c.attrBlockRange = h.range.get(hold);
        h.scale.update(value(player, Attributes.SCALE, 1.0), hold, confirm);
        c.attrScale = h.scale.get(hold);
        double waterEff = value(player, Attributes.WATER_MOVEMENT_EFFICIENCY, 0.0);
        double moveEff = value(player, Attributes.MOVEMENT_EFFICIENCY, 0.0);
        h.waterEffMin.update(waterEff, hold, confirm);
        h.waterEffMax.update(waterEff, hold, confirm);
        h.moveEffMin.update(moveEff, hold, confirm);
        h.moveEffMax.update(moveEff, hold, confirm);
        c.attrWaterEffMin = h.waterEffMin.get(hold);
        c.attrWaterEffMax = h.waterEffMax.get(hold);
        c.attrMoveEffMin = h.moveEffMin.get(hold);
        c.attrMoveEffMax = h.moveEffMax.get(hold);
        double frictionMod = value(player, Attributes.FRICTION_MODIFIER, 1.0);
        double airDragMod = value(player, Attributes.AIR_DRAG_MODIFIER, 1.0);
        double bounciness = value(player, Attributes.BOUNCINESS, 0.0);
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
        ItemStack boots = player.getItemBySlot(EquipmentSlot.FEET);
        c.leatherBoots = boots.is(Items.LEATHER_BOOTS);
        c.soulSpeed = enchantment(player, Enchantments.SOUL_SPEED, boots) > 0;
        h.entityRange.update(value(player, Attributes.ENTITY_INTERACTION_RANGE, 3.0), hold);
        c.attrEntityRange = h.entityRange.get(hold);
        c.attrAttackSpeed = value(player, Attributes.ATTACK_SPEED, 4.0);
        c.attrAttackDamage = value(player, Attributes.ATTACK_DAMAGE, 1.0);
        c.attrAttackKnockback = value(player, Attributes.ATTACK_KNOCKBACK, 0.0);
        ItemStack hand = player.getMainHandItem();
        c.heldKnockbackLevel = enchantment(player, Enchantments.KNOCKBACK, hand);
        String handName = FabricPlayerHandle.itemName(hand);
        c.heldSpear = handName.endsWith("SPEAR");
        if (c.heldSpear) {
            c.heldSpearLunge = enchantment(player, Enchantments.LUNGE, hand) != 0;
            c.spearSeenAt = now;
        } else {
            c.heldSpearLunge = false;
        }
        AttackRange range = hand.get(DataComponents.ATTACK_RANGE);
        h.itemReach.update(range == null ? 0.0 : range.maxReach(), hold);
        h.itemReachMargin.update(range == null ? 0.0 : range.hitboxMargin(), hold);
        c.itemReach = h.itemReach.get(hold);
        c.itemReachMargin = h.itemReachMargin.get(hold);
        if (!handName.equals(c.heldItemType)) {
            c.heldItemType = handName;
            c.heldItemChangedAt = now;
        }
        h.useSeen.put(useSpeed(hand), now);
        h.useSeen.put(useSpeed(player.getOffhandItem()), now);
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
        // lowPose and crawling are sampled every tick (sampleTick), with the liquids of the box
        c.jumpBoostAmplifier = (int) Math.round(h.jumpBoost.get(hold));
        c.attributesKnown = true;
        if (player.hasEffect(MobEffects.LEVITATION)) {
            c.lastLevitationAt = now;
        }
        if (player.hasEffect(MobEffects.SLOW_FALLING)) {
            c.lastSlowFallingAt = now;
        }
        c.blind = player.hasEffect(MobEffects.BLINDNESS);
        int food = player.getFoodData().getFoodLevel();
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
            if (player.getInventory().getItem(slot).is(net.minecraft.tags.ItemTags.AXES)) {
                axes |= 1 << slot;
            }
        }
        c.hotbarAxes = axes;
        if (c.elytraWorn) {
            c.lastElytraWornAt = now;
        }
        if (player.isFallFlying()) {
            c.lastGlideAt = now;
        }
        c.creative = player.isCreative() || player.isSpectator();
        if (player.getAbilities().mayfly || player.getAbilities().flying || c.creative) {
            data.markCouldFly(now);
        }
    }

    // =====================================================================
    //  every 10 ticks
    // =====================================================================

    private void syncPlayer(ServerPlayer player, PlayerData data) {
        data.setInVehicle(player.isPassenger());
        int ping = player.connection == null ? 0 : player.connection.latency();
        data.setTransactionPing(data.getPingSpoofCheck().correctedPing(ping));
        data.decayVl(0.02);
    }

    // =====================================================================
    //  pieces (as in WorldSampler / PrismaPlugin)
    // =====================================================================

    private BlockState state(ServerLevel level, int x, int y, int z) {
        return level.getBlockState(cursor.set(x, y, z));
    }

    private String name(ServerLevel level, int x, int y, int z) {
        return FabricBlockWorld.blockName(state(level, x, y, z));
    }

    private String name(ServerLevel level, BlockPos pos) {
        return FabricBlockWorld.blockName(level.getBlockState(pos));
    }

    /** A block whose collision rises above its cell: a fence, a wall, a closed fence gate. */
    private boolean tallBelow(ServerLevel level, int x, int y, int z) {
        VoxelShape shape = state(level, x, y, z).getCollisionShape(level, cursor);
        return !shape.isEmpty() && shape.max(net.minecraft.core.Direction.Axis.Y) > 1.0 + 1.0e-6;
    }

    private boolean passable(ServerLevel level, int x, int y, int z) {
        return state(level, x, y, z).getCollisionShape(level, cursor).isEmpty();
    }

    private static boolean isLiquid(String name) {
        return name.equals("WATER") || name.equals("LAVA");
    }

    private static boolean collides(ServerLevel level, AABB box) {
        return !level.noCollision(box);
    }

    private int support(ServerLevel level, double x, double y, double z, double width, boolean leatherBoots) {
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
        int y0 = floor(minY) - 1;
        int y1 = floor(maxY);
        boolean soft = false;
        for (int bx = x0; bx <= x1; bx++) {
            for (int bz = z0; bz <= z1; bz++) {
                for (int by = y0; by <= y1; by++) {
                    BlockState state = state(level, bx, by, bz);
                    if (state.isAir()) {
                        continue;
                    }
                    String name = FabricBlockWorld.blockName(state);
                    if (name.equals("SCAFFOLDING") || (leatherBoots && name.equals("POWDER_SNOW"))) {
                        double top = by + 1.0;
                        if (top >= minY && top <= maxY + 1.0e-3) {
                            soft = true;
                        }
                        continue;
                    }
                    VoxelShape shape = state.getCollisionShape(level, cursor);
                    for (AABB box : shape.toAabbs()) {
                        if (box.minX + bx < maxX && box.maxX + bx > minX && box.minY + by < maxY && box.maxY + by > minY
                                && box.minZ + bz < maxZ && box.maxZ + bz > minZ) {
                            return SUPPORT_BLOCK;
                        }
                    }
                }
            }
        }
        if (soft) {
            return SUPPORT_SOFT;
        }
        if (collides(level, new AABB(minX, minY, minZ, maxX, maxY, maxZ))) {
            return SUPPORT_ENTITY;
        }
        return SUPPORT_NONE;
    }

    private static final class Scan {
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

    private boolean geyserBelow(ServerLevel level, int bx, double y, int bz) {
        int top = floor(y);
        for (int by = top; by >= top - 25; by--) {
            BlockState state = state(level, bx, by, bz);
            if (FabricBlockWorld.blockName(state).equals("POTENT_SULFUR")) {
                return true;
            }
            if (!state.getCollisionShape(level, cursor).isEmpty()) {
                return false;
            }
        }
        return false;
    }

    private void scanBody(ServerLevel level, double x, double y, double z, double width, double height, Scan scan) {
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
                    BlockState state = state(level, bx, by, bz);
                    if (state.isAir()) {
                        continue;
                    }
                    switch (FabricBlockWorld.blockName(state)) {
                        case "WATER", "KELP", "KELP_PLANT", "SEAGRASS", "TALL_SEAGRASS" -> scan.water = true;
                        case "BUBBLE_COLUMN" -> {
                            scan.water = true;
                            scan.bubble = true;
                        }
                        case "LAVA" -> scan.lava = true;
                        case "COBWEB" -> scan.web = true;
                        case "POWDER_SNOW" -> scan.powderSnow = true;
                        case "SWEET_BERRY_BUSH" -> scan.berryBush = true;
                        case "HONEY_BLOCK" -> scan.honey = true;
                        default -> {
                            if (state.hasProperty(BlockStateProperties.WATERLOGGED)
                                    && state.getValue(BlockStateProperties.WATERLOGGED)) {
                                scan.water = true;
                            }
                        }
                    }
                }
            }
        }
        BlockState feet = state(level, floor(x), floor(y), floor(z));
        String feetName = FabricBlockWorld.blockName(feet);
        if (isClimbable(feetName)) {
            scan.climbable = true;
        } else if (feetName.contains("TRAPDOOR")) {
            boolean open = feet.hasProperty(BlockStateProperties.OPEN) && feet.getValue(BlockStateProperties.OPEN);
            if (open && name(level, floor(x), floor(y) - 1, floor(z)).equals("LADDER")) {
                scan.climbable = true;
            }
        }
    }

    private void scanBelow(ServerLevel level, double x, double y, double z, double width, Scan scan) {
        double half = width / 2.0 - 0.001;
        double[] offsets = {-half, half};
        for (double dx : offsets) {
            for (double dz : offsets) {
                int bx = floor(x + dx);
                int bz = floor(z + dz);
                if (geyserBelow(level, bx, y - 0.001, bz)) {
                    scan.geyser = true;
                }
                for (double dy : new double[]{0.2, 0.5}) {
                    String name = name(level, bx, floor(y - dy), bz);
                    if (name.equals("SLIME_BLOCK") || name.endsWith("_BED") || name.equals("HONEY_BLOCK")
                            || name.equals("SHELF_MUSHROOM")) {
                        scan.bounce = true;
                    }
                    if (name.equals("SOUL_SAND") || name.equals("SOUL_SOIL")) {
                        scan.soul = true;
                    }
                }
                String name = name(level, bx, floor(y - 0.1), bz);
                if (name.equals("WATER") || name.equals("BUBBLE_COLUMN")) {
                    scan.waterBelow = true;
                }
            }
        }
    }

    private double[] friction(ServerLevel level, double x, double y, double z, double width) {
        double half = width / 2.0 - 0.001;
        double min = Double.MAX_VALUE;
        double max = 0.0;
        int by = floor(y - 0.500001);
        double[][] points = {{0, 0}, {-half, -half}, {-half, half}, {half, -half}, {half, half}};
        for (double[] o : points) {
            double f = MovementPredictor.frictionOf(name(level, floor(x + o[0]), by, floor(z + o[1])));
            min = Math.min(min, f);
            max = Math.max(max, f);
        }
        return new double[]{min, max};
    }

    private static boolean hasCeiling(ServerLevel level, double x, double y, double z, double width, double height) {
        double half = width / 2.0 - 1.0e-3;
        return collides(level, new AABB(x - half, y + height, z - half, x + half, y + height + 1.3, z + half));
    }

    private static boolean touchingWall(ServerLevel level, double x, double y, double z, double width, double height) {
        double half = width / 2.0;
        double reach = 0.06;
        return collides(level, new AABB(x + half, y + 0.01, z - half + 0.01, x + half + reach, y + height - 0.01,
                z + half - 0.01))
                || collides(level, new AABB(x - half - reach, y + 0.01, z - half + 0.01, x - half, y + height - 0.01,
                z + half - 0.01))
                || collides(level, new AABB(x - half + 0.01, y + 0.01, z + half, x + half - 0.01, y + height - 0.01,
                z + half + reach))
                || collides(level, new AABB(x - half + 0.01, y + 0.01, z - half - reach, x + half - 0.01,
                y + height - 0.01, z - half));
    }

    private static boolean isClimbable(String name) {
        return name.equals("LADDER") || name.equals("VINE") || name.equals("SCAFFOLDING")
                || name.startsWith("CAVE_VINES") || name.startsWith("TWISTING_VINES")
                || name.startsWith("WEEPING_VINES");
    }

    private static boolean areaLoaded(ServerLevel level, double x, double z) {
        int cx0 = floor(x - 2.0) >> 4;
        int cx1 = floor(x + 2.0) >> 4;
        int cz0 = floor(z - 2.0) >> 4;
        int cz1 = floor(z + 2.0) >> 4;
        for (int cx = cx0; cx <= cx1; cx++) {
            for (int cz = cz0; cz <= cz1; cz++) {
                if (!level.hasChunk(cx, cz)) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean specialCell(ServerLevel level, int x, int y, int z) {
        if (y < level.getMinY() || y > level.getMaxY() || !level.hasChunk(x >> 4, z >> 4)) {
            return false;
        }
        BlockState state = state(level, x, y, z);
        if (state.isAir()) {
            return false;
        }
        if (NearbySpecials.specialName(FabricBlockWorld.blockName(state))) {
            return true;
        }
        return state.hasProperty(BlockStateProperties.WATERLOGGED) && state.getValue(BlockStateProperties.WATERLOGGED);
    }

    /**
     * Like PrismaPlugin.isInsideBlock: the low part of the box (NoClipCheck.judgedBox), without the
     * blocks that changed with the whole box already inside them (NoClipCells), from the layer under
     * the box (fences, walls and gates there are 1.5 high).
     */
    private boolean isInsideBlock(ServerPlayer player, dev.prisma.ac.check.movement.NoClipCells cells) {
        ServerLevel level = player.level();
        AABB full = player.getBoundingBox();
        AABB body = full.deflate(dev.prisma.ac.check.movement.NoClipCheck.SHRINK);
        double[] b = dev.prisma.ac.check.movement.NoClipCheck.judgedBox(full.minX, full.minY, full.minZ, full.maxX,
                full.maxY, full.maxZ);
        AABB box = new AABB(b[0], b[1], b[2], b[3], b[4], b[5]);
        boolean inside = false;
        cells.begin(level);
        try {
            for (int x = floor(body.minX); x <= floor(body.maxX); x++) {
                for (int y = floor(body.minY) - 1; y <= floor(body.maxY); y++) {
                    for (int z = floor(body.minZ); z <= floor(body.maxZ); z++) {
                        BlockState state = state(level, x, y, z);
                        boolean inBody = false;
                        boolean inJudged = false;
                        VoxelShape shape = state.getCollisionShape(level, cursor);
                        if (!shape.isEmpty()) {
                            String name = FabricBlockWorld.blockName(state);
                            if (!name.contains("SCAFFOLDING") && !name.contains("POWDER_SNOW")) {
                                inBody = overlaps(shape, body.move(-x, -y, -z));
                                inJudged = inBody && overlaps(shape, box.move(-x, -y, -z));
                            }
                        }
                        if (!cells.held(x, y, z, state, inBody) && inJudged) {
                            inside = true;
                        }
                    }
                }
            }
        } finally {
            cells.end();
        }
        return inside;
    }

    private static boolean overlaps(VoxelShape shape, AABB local) {
        for (AABB part : shape.toAabbs()) {
            if (part.intersects(local)) {
                return true;
            }
        }
        return false;
    }

    private boolean isInsidePortal(ServerPlayer player) {
        ServerLevel level = player.level();
        AABB box = player.getBoundingBox();
        for (int x = floor(box.minX); x <= floor(box.maxX); x++) {
            for (int y = floor(box.minY); y <= floor(box.maxY); y++) {
                for (int z = floor(box.minZ); z <= floor(box.maxZ); z++) {
                    if (!level.hasChunk(x >> 4, z >> 4)) {
                        continue;
                    }
                    BlockState state = state(level, x, y, z);
                    if (!FabricBlockWorld.blockName(state).equals("NETHER_PORTAL")) {
                        continue;
                    }
                    VoxelShape shape = state.getShape(level, cursor);
                    if (shape.isEmpty()) {
                        return true;
                    }
                    AABB local = box.move(-x, -y, -z);
                    for (AABB part : shape.toAabbs()) {
                        if (part.intersects(local)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /** the walls as the knockback leaves (see {@link FabricEvents#onKnockbackSent}). */
    void sampleWallsNow(ServerPlayer player, PlayerData data, net.minecraft.world.phys.Vec3 velocity) {
        double[] pending = data.getPendingVelocities().maxUngraded();
        sampleWalls(player, data.getContext(), new double[]{
                Math.max(pending[0], Math.hypot(velocity.x, velocity.z)), Math.max(pending[1], velocity.y)});
    }

    private void sampleWalls(ServerPlayer player, MovementContext c, double[] pending) {
        ServerLevel level = player.level();
        double x = player.getX();
        double y = player.getY();
        double z = player.getZ();
        double reach = Math.min(2.0, Math.max(0.75, 0.35 + pending[0]));
        double lift = Math.min(1.5, Math.max(0.0, pending[1]));
        c.blockedPosX = wallAt(level, x, y, z, 1, 0, reach, lift);
        c.blockedNegX = wallAt(level, x, y, z, -1, 0, reach, lift);
        c.blockedPosZ = wallAt(level, x, y, z, 0, 1, reach, lift);
        c.blockedNegZ = wallAt(level, x, y, z, 0, -1, reach, lift);
        c.blockedAt = Clock.millis();
    }

    private boolean wallAt(ServerLevel level, double x, double y, double z, int dirX, int dirZ, double reach,
                           double lift) {
        double[] sides = {-0.29, 0.29};
        for (double d = 0.35; d - 0.45 < reach; d += 0.45) {
            for (int lv = 0; lv < (lift > 0.3 ? 4 : 2); lv++) {
                double hh = lv == 0 ? 0.1 : lv == 1 ? 1.5 : lv == 2 ? lift + 0.1 : lift + 1.5;
                for (double side : sides) {
                    double px = x + dirX * d + (dirX == 0 ? side : 0.0);
                    double pz = z + dirZ * d + (dirZ == 0 ? side : 0.0);
                    int fy = floor(y + hh);
                    if (!passable(level, floor(px), fy, floor(pz))) {
                        return true;
                    }
                    // fences, walls and closed fence gates stand 1.5 high, and their top half is in
                    // the cell above them, which has no shape of its own (a jump next to a fence)
                    if (y + hh - fy < 0.5 && tallBelow(level, floor(px), fy - 1, floor(pz))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void sampleVehicle(ServerPlayer player, MovementContext c) {
        Entity vehicle = player.getVehicle();
        if (vehicle == null) {
            c.inBoat = false;
            c.vehicleSupported = true;
            c.vehicleId = -1;
            c.vehicleControl = MovementContext.CONTROL_UNKNOWN;
            c.vehicleGround = "";
            return;
        }
        String type = PrismaFabric.bukkitTypeName(vehicle);
        long now = Clock.millis();
        if (c.vehicleId != vehicle.getId()) {
            c.vehicleMountedAt = now;
        }
        c.vehicleId = vehicle.getId();
        c.lastVehicleAt = now;
        c.vehicleTypeName = type;
        // who steers: the vehicle's own rule (controlling passenger), as the game decides it
        Entity controller = vehicle.getControllingPassenger();
        boolean steerable = controller != null || type.contains("BOAT") || type.contains("RAFT");
        int control = !steerable ? MovementContext.CONTROL_UNKNOWN
                : controller == player ? MovementContext.CONTROL_YES : MovementContext.CONTROL_NO;
        if (type.contains("MINECART") || type.equals("LLAMA") || type.equals("TRADER_LLAMA")) {
            control = MovementContext.CONTROL_NO;
            c.vehicleMissing = dev.prisma.ac.gui.Lang.t("controllo (non si guida)", "control (cannot be steered)");
        } else if (control == MovementContext.CONTROL_NO) {
            c.vehicleMissing = dev.prisma.ac.gui.Lang.t("il posto davanti, la sella o l'esca", "the front seat, a saddle or the bait");
        }
        c.vehicleControl = control;
        if (control == MovementContext.CONTROL_YES) {
            c.vehicleControlAt = now;
        }
        if (!(type.contains("BOAT") || type.contains("RAFT"))) {
            c.inBoat = false;
            c.vehicleSupported = true;
            c.vehicleGround = "";
            return;
        }
        c.inBoat = true;
        c.vehicleY = vehicle.getY();
        AABB box = vehicle.getBoundingBox();
        ServerLevel level = player.level();
        double[] xs = {box.minX + 0.01, (box.minX + box.maxX) / 2, box.maxX - 0.01};
        double[] zs = {box.minZ + 0.01, (box.minZ + box.maxZ) / 2, box.maxZ - 0.01};
        boolean supported = false;
        boolean water = false;
        boolean bounce = false;
        for (double x : xs) {
            for (double z : zs) {
                int bx = floor(x);
                int bz = floor(z);
                int by = floor(box.minY - 0.05);
                String name = name(level, bx, by, bz);
                if (x == xs[1] && z == zs[1]) {
                    // what the centre of the boat rests on (the #VEHICLE rows of /prisma record)
                    c.vehicleGround = name;
                }
                if (!passable(level, bx, by, bz)) {
                    supported = true;
                }
                if (name.contains("SLIME") || name.contains("BED") || name.contains("HONEY")) {
                    bounce = true;
                }
                for (double dy : new double[]{0.1, -0.3, -0.6}) {
                    String n = name(level, bx, floor(box.minY + dy), bz);
                    if (isLiquid(n) || n.contains("WATER") || n.contains("BUBBLE") || n.contains("KELP")
                            || n.contains("SEAGRASS")) {
                        water = true;
                    }
                }
            }
        }
        c.vehicleSupported = supported || water;
        if (supported) {
            c.vehicleSupportedAt = now;
        }
        if (water) {
            c.vehicleWaterAt = now;
        }
        if (bounce) {
            c.vehicleBounceAt = now;
        }
    }

    private static boolean canGlide(ServerPlayer player) {
        for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS,
                EquipmentSlot.FEET}) {
            ItemStack item = player.getItemBySlot(slot);
            if (!item.isEmpty() && item.has(DataComponents.GLIDER)) {
                return true;
            }
        }
        return false;
    }

    private static float useSpeed(ItemStack stack) {
        UseEffects effects = stack.isEmpty() ? null : stack.get(DataComponents.USE_EFFECTS);
        return effects == null ? 0.2F : effects.speedMultiplier();
    }

    private static int enchantment(ServerPlayer player, ResourceKey<Enchantment> key, ItemStack stack) {
        if (stack.isEmpty()) {
            return 0;
        }
        try {
            Holder<Enchantment> holder = player.level().registryAccess().lookupOrThrow(Registries.ENCHANTMENT)
                    .getOrThrow(key);
            return EnchantmentHelper.getItemEnchantmentLevel(holder, stack);
        } catch (Throwable missing) {
            return 0;
        }
    }

    private static int amplifier(ServerPlayer player, Holder<MobEffect> effect) {
        MobEffectInstance instance = player.getEffect(effect);
        return instance == null ? 0 : instance.getAmplifier() + 1;
    }

    private static double value(ServerPlayer player, Holder<Attribute> attribute, double fallback) {
        AttributeInstance instance = player.getAttribute(attribute);
        return instance == null ? fallback : instance.getValue();
    }

    /** MOVEMENT_SPEED recomputed WITHOUT the sprint modifier (the engine applies sprint from the packets). */
    private static double speedWithoutSprint(AttributeInstance instance, double fallback) {
        if (instance == null) {
            return fallback;
        }
        double base = instance.getBaseValue();
        double add = 0.0;
        double scalar = 0.0;
        double multiply = 1.0;
        for (AttributeModifier modifier : instance.getModifiers()) {
            if ("sprinting".equals(modifier.id().getPath())) {
                continue;
            }
            switch (modifier.operation()) {
                case ADD_VALUE -> add += modifier.amount();
                case ADD_MULTIPLIED_BASE -> scalar += modifier.amount();
                case ADD_MULTIPLIED_TOTAL -> multiply *= 1.0 + modifier.amount();
                default -> {
                }
            }
        }
        double first = base + add;
        return Math.max(0.0, (first + first * scalar) * multiply);
    }

    private static double distanceSq(double[] p, double x, double y, double z) {
        double dx = p[0] - x;
        double dy = p[1] - y;
        double dz = p[2] - z;
        return dx * dx + dy * dy + dz * dz;
    }

    private static int floor(double v) {
        return (int) Math.floor(v);
    }
}
