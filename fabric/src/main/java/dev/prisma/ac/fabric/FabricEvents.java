package dev.prisma.ac.fabric;

import dev.prisma.ac.check.combat.HitRaycast;
import dev.prisma.ac.data.AttackInfo;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.PlaceInfo;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.TickTape;
import dev.prisma.ac.util.Clock;
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityLevelChangeEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.List;

/**
 * The server events the checks need: the Fabric side of the Bukkit plugin's WorldListener, MitigationListener and
 * PhysicsListener (hits, damage, block breaks and placements, clicks, item use, deaths, respawns, teleports). Where
 * Fabric API has no event, a mixin calls in here (dev.prisma.ac.fabric.mixin).
 */
public final class FabricEvents {

    private static PrismaFabric mod;

    private FabricEvents() {
    }

    static void register(PrismaFabric owner) {
        mod = owner;
        // a player frozen by the staff (/pfreeze) does nothing but look around and chat: checked first
        AttackEntityCallback.EVENT.register((player, level, hand, entity, hit) ->
                player instanceof ServerPlayer sp && (frozen(sp) || !onAttack(sp, entity))
                        ? InteractionResult.FAIL : InteractionResult.PASS);
        AttackBlockCallback.EVENT.register((player, level, hand, pos, direction) -> {
            if (player instanceof ServerPlayer sp) {
                if (frozen(sp)) {
                    return InteractionResult.FAIL;
                }
                onLeftClickBlock(sp);
            }
            return InteractionResult.PASS;
        });
        UseBlockCallback.EVENT.register((player, level, hand, hit) ->
                player instanceof ServerPlayer sp && (frozen(sp) || !onUseBlock(sp, hand, hit))
                        ? InteractionResult.FAIL : InteractionResult.PASS);
        UseItemCallback.EVENT.register((player, level, hand) ->
                player instanceof ServerPlayer sp && (frozen(sp) || !onUseItem(sp, hand))
                        ? InteractionResult.FAIL : InteractionResult.PASS);
        UseEntityCallback.EVENT.register((player, level, hand, entity, hit) ->
                player instanceof ServerPlayer sp && frozen(sp) ? InteractionResult.FAIL : InteractionResult.PASS);
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) ->
                !(entity instanceof ServerPlayer victim && (frozen(victim)
                        || mod.vanish() != null && mod.vanish().isInvulnerable(victim)))
                        && !(source.getEntity() instanceof ServerPlayer attacker && frozen(attacker)));
        PlayerBlockBreakEvents.BEFORE.register((level, player, pos, state, blockEntity) ->
                !(player instanceof ServerPlayer sp) || !frozen(sp) && beforeBreak(sp, pos));
        PlayerBlockBreakEvents.AFTER.register((level, player, pos, state, blockEntity) -> {
            if (player instanceof ServerPlayer sp) {
                afterBreak(sp, pos);
            }
        });
        PlayerBlockBreakEvents.CANCELED.register((level, player, pos, state, blockEntity) -> {
            PlayerData data = data(player);
            if (data != null) {
                data.markBlockChange(pos.getX(), pos.getY(), pos.getZ());
            }
        });
        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, base, taken, blocked) -> {
            if (entity instanceof ServerPlayer sp) {
                mod.visibility().onDamaged(sp, source.getEntity());
                PlayerData data = data(sp);
                if (data != null) {
                    if (source.getEntity() != null || source.is(net.minecraft.tags.DamageTypeTags.IS_EXPLOSION)) {
                        data.setLastDamage(Clock.millis());
                    } else {
                        data.setLastSoftDamage(Clock.millis());
                    }
                }
            }
        });
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayer sp) {
                PlayerData data = data(sp);
                if (data != null) {
                    boolean immediate = false;
                    try {
                        immediate = sp.level().getGameRules().get(net.minecraft.world.level.gamerules.GameRules.IMMEDIATE_RESPAWN);
                    } catch (Throwable unknown) {
                        // gamerule API changed: the screen is assumed
                    }
                    data.getAutoRespawnCheck().onDeath(immediate);
                }
            }
        });
        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> {
            reset(newPlayer);
            mod.antiXray().track(newPlayer);
            mod.visibility().onRespawn(oldPlayer, newPlayer);
        });
        ServerEntityLevelChangeEvents.AFTER_PLAYER_CHANGE_LEVEL.register((player, origin, destination) -> {
            reset(player);
            mod.antiXray().track(player);
            mod.visibility().onWorldChange(player); // no direction left from the other world
        });
    }

    private static PlayerData data(net.minecraft.world.entity.player.Player player) {
        return mod == null || player == null ? null : mod.dataManager().get(player.getUUID());
    }

    private static boolean bypass(ServerPlayer player) {
        return Perms.has(player, "prisma.bypass");
    }

    /** From the teleport mixin: a teleport within the same world. */
    public static void teleported(ServerPlayer player) {
        reset(player);
        if (mod != null) {
            mod.antiXray().teleported(player);
            if (mod.freeze() != null) {
                mod.freeze().onTeleported(player);
            }
        }
    }

    /** Frozen by the staff (/pfreeze): no actions until released. */
    static boolean frozen(ServerPlayer player) {
        return mod != null && mod.freeze() != null && mod.freeze().isFrozen(player);
    }

    /**
     * From the connection mixin, before the action runs: drops and hand swaps are refused to a frozen player, and
     * hand swaps also while the mitigation blocks clicks.
     */
    public static boolean allowPlayerAction(ServerPlayer player, boolean drop, boolean swap) {
        if ((drop || swap) && frozen(player)) {
            return false;
        }
        return !swap || allowClick(player);
    }

    /** From the connection mixin (network thread): a command typed by a frozen player, unless allowed. */
    public static boolean allowCommand(ServerPlayer player, String command) {
        if (mod == null || mod.freeze() == null || mod.freeze().allowsCommand(player, command)) {
            return true;
        }
        player.sendSystemMessage(FabricPlatform.text(dev.prisma.ac.gui.Lang.t("&cSei fermato: non puoi usare comandi.",
                "&cYou are frozen: you cannot use commands.")));
        return false;
    }

    /** From the block update mixin (every block change the clients are told about). */
    public static void blockUpdated(ServerLevel level, BlockPos pos, BlockState before, BlockState after) {
        if (mod != null && mod.server() != null && mod.server().isSameThread()) {
            mod.antiXray().blockUpdated(level, pos, before, after);
        }
    }

    /** The mitigation's safe position follows the server's own moves (respawn, world change, teleports). */
    public static void reset(ServerPlayer player) {
        PlayerData data = data(player);
        if (data != null) {
            data.getMitigation().resetTo(player.getX(), player.getY(), player.getZ(), Clock.millis());
        }
    }

    // =====================================================================
    //  hits
    // =====================================================================

    /** @return false to cancel the hit */
    private static boolean onAttack(ServerPlayer player, Entity victim) {
        PlayerData data = data(player);
        if (data == null || bypass(player)) {
            return true;
        }
        long now = Clock.millis();
        boolean using = player.isUsingItem();
        if (data.getMultiActionCheck().onAttack(using, data.getContext().usingSince, data.getLastUseItemAt(), now,
                using ? new FabricPlayerHandle(player).itemInUse() : "")) {
            return false;
        }
        if (player.getMainHandItem().is(Items.MACE) && !player.isFallFlying()) {
            double legit = data.getMaceCheck().judgeSmash(victim.getId(), player.fallDistance);
            if (!Double.isNaN(legit)) {
                player.fallDistance = legit;
                return false;
            }
        }
        Vec3 eye = player.getEyePosition();
        double raw = eye.distanceTo(victim.position());
        double best = raw;
        int targetId = victim.getId();
        double width = victim.getBbWidth();
        double height = victim.getBbHeight();
        if (victim instanceof LivingEntity && !(victim instanceof ServerPlayer)) {
            ClientEntityView.noteMobDimensions(targetId, width, height, now);
        }
        AABB box = victim.getBoundingBox();
        List<double[]> boxes = new ArrayList<>(9);
        boxes.add(new double[]{box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ});
        for (double[] past : data.getTargetHistory()) {
            if (past == null || (int) past[0] != targetId) {
                continue;
            }
            double dx = past[1] - eye.x;
            double dy = past[2] - eye.y;
            double dz = past[3] - eye.z;
            best = Math.min(best, Math.sqrt(dx * dx + dy * dy + dz * dz));
            boxes.add(new double[]{past[1] - width / 2, past[2] - height / 2, past[3] - width / 2,
                    past[1] + width / 2, past[2] + height / 2, past[3] + width / 2});
        }
        // hand no clip: the boxes the attacker could have seen within its ping, for players
        List<double[]> seen = boxes;
        int ping = Math.max(0, player.connection == null ? 0 : player.connection.latency());
        if (victim instanceof ServerPlayer) {
            seen = mod.sampler().entityHistory().boxesWithin(targetId, ping + 250L);
            seen.add(new double[]{box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ});
        }
        FabricBlockWorld world = new FabricBlockWorld(player.level());
        dev.prisma.ac.math.Vec2f look = data.getRotation();
        HitRaycast ray = new HitRaycast();
        HitRaycast.Result result = ray.testEntity(world, player.getX(), player.getY(), player.getZ(),
                noClipEyeHeights(player.getEyeHeight()), seen, look.getX(), look.getY());
        int[] wall = ray.getLastBlocker();
        if (result == HitRaycast.Result.BLOCKED && wall != null
                && data.blockChangedRecently(wall[0], wall[1], wall[2], ping + 300L)) {
            result = HitRaycast.Result.UNKNOWN;
        }
        String blocker = wall == null ? "" : world.blockName(wall[0], wall[1], wall[2]);
        boolean cancel = result == HitRaycast.Result.BLOCKED && data.getHandNoClipCheck().cancelsThroughWalls();
        if (victim instanceof EndCrystal) {
            double cx = Math.max(box.minX, Math.min(eye.x, box.maxX));
            double cy = Math.max(box.minY, Math.min(eye.y, box.maxY));
            double cz = Math.max(box.minZ, Math.min(eye.z, box.maxZ));
            best = Math.sqrt((cx - eye.x) * (cx - eye.x) + (cy - eye.y) * (cy - eye.y) + (cz - eye.z) * (cz - eye.z));
        }
        AttackInfo info = new AttackInfo(best, raw, result != HitRaycast.Result.BLOCKED, data.getTransactionPing(),
                result.name(), blocker);
        info.setCritical(critical(player));
        if (victim instanceof LivingEntity living) {
            judgeHitboxLater(player, data, living);
        }
        data.handleAttackContext(info);
        return !cancel;
    }

    /** Vanilla's critical hit conditions (Player.attack), as the plugin computes them on Spigot. */
    private static Boolean critical(ServerPlayer player) {
        return player.fallDistance > 0.0 && !player.onGround() && !player.onClimbable() && !player.isInWater()
                && !player.hasEffect(MobEffects.BLINDNESS) && !player.isPassenger() && !player.isSprinting();
    }

    private static void judgeHitboxLater(ServerPlayer player, PlayerData data, LivingEntity victim) {
        PlayerData.AttackStamp stamp = data.findAttackStamp(victim.getId());
        if (stamp == null || stamp.displayCenters == null || stamp.displayCenters.isEmpty()) {
            return;
        }
        PlayerData victimData = victim instanceof ServerPlayer vp ? mod.dataManager().get(vp.getUUID()) : null;
        if (victim.isPassenger() || (victimData != null && (victimData.teleportSentRecently()
                || Clock.millis() - victimData.getContext().lastVehicleAt < 1500L))) {
            return;
        }
        double width = victim.getBbWidth();
        double height = victim.getBbHeight();
        for (double[] b : mod.sampler().entityHistory().boxesWithin(victim.getId(), 1000L)) {
            height = Math.max(height, b[4] - b[1]);
            width = Math.max(width, b[3] - b[0]);
        }
        final List<double[]> boxes = new ArrayList<>(stamp.displayCenters.size());
        for (double[] c : stamp.displayCenters) {
            boxes.add(new double[]{c[0] - width / 2.0, c[1], c[2] - width / 2.0, c[0] + width / 2.0, c[1] + height,
                    c[2] + width / 2.0});
        }
        final double fx = player.getX();
        final double fy = player.getY();
        final double fz = player.getZ();
        final double[] eyes = eyeHeights(player.getEyeHeight());
        final double expand = mod.settings().getCheckValue("hitbox", "expand", 0.03);
        withActionRotation(data, stamp.rotationSeq, stamp.clientTick, 0, rotations -> {
            if (rotations.isEmpty()) {
                return;
            }
            double withMargin = dev.prisma.ac.check.combat.HitboxResolver.miss(fx, fy, fz, eyes, rotations, boxes,
                    expand, 7.0);
            if (withMargin == Double.MAX_VALUE) {
                return;
            }
            double exact = withMargin <= 0.0 && expand > 0.0
                    ? dev.prisma.ac.check.combat.HitboxResolver.miss(fx, fy, fz, eyes, rotations, boxes, 0.0, 7.0)
                    : withMargin + expand;
            data.getHitboxCheck().judge(withMargin, exact);
        });
    }

    /** The rotation of an action arrives with the movement of the same client tick: retried every tick, up to 4. */
    private static void withActionRotation(PlayerData data, int seq, long tick, int attempt,
                                           java.util.function.Consumer<List<float[]>> then) {
        List<float[]> rotations = data.rotationsForAction(seq, tick, attempt >= 4);
        if (rotations == null) {
            mod.platform().runSync(() -> withActionRotation(data, seq, tick, attempt + 1, then));
            return;
        }
        then.accept(rotations);
    }

    // =====================================================================
    //  blocks
    // =====================================================================

    private static void onLeftClickBlock(ServerPlayer player) {
        PlayerData data = data(player);
        if (data == null || player.isSpectator() || bypass(player)) {
            return;
        }
        if (player.isUsingItem()) {
            data.getMultiActionCheck().onDigStart(true, data.getContext().usingSince, data.getLastUseItemAt(),
                    Clock.millis(), new FabricPlayerHandle(player).itemInUse());
        }
    }

    /** @return false to deny the click */
    private static boolean onUseBlock(ServerPlayer player, InteractionHand hand, BlockHitResult hit) {
        PlayerData data = data(player);
        if (data == null || player.isSpectator()) {
            return true;
        }
        BlockPos pos = hit.getBlockPos();
        Vec3 at = hit.getLocation();
        data.getTickTape().beginInteraction(pos.getX(), pos.getY(), pos.getZ(),
                hand == InteractionHand.OFF_HAND ? TickTape.OFF_HAND : TickTape.MAIN_HAND,
                new double[]{at.x - pos.getX(), at.y - pos.getY(), at.z - pos.getZ()});
        if (bypass(player)) {
            return true;
        }
        long now = Clock.millis();
        data.setLastInteraction(new PlayerData.Interaction(pos.getX(), pos.getY(), pos.getZ(),
                hit.getDirection().name(), new double[]{at.x, at.y, at.z}, now));
        if (!player.getItemInHand(hand).isEmpty() && data.getMitigation().isUseBlocked(now)) {
            return false;
        }
        if (!crystalAnchorClick(player, data, hand, pos)) {
            // the client already took the crystal or the glowstone out of its inventory (it predicts it)
            player.containerMenu.sendAllDataToRemote();
            return false;
        }
        // hand no clip on right clicks (chests, doors, buttons): the ray from the eyes to the clicked block
        FabricBlockWorld world = new FabricBlockWorld(player.level());
        List<double[]> points = new ArrayList<>();
        points.add(new double[]{at.x, at.y, at.z});
        Direction face = hit.getDirection();
        points.addAll(HitRaycast.facePoints(pos.getX(), pos.getY(), pos.getZ(), face.getStepX(), face.getStepY(),
                face.getStepZ()));
        double[] eyes = noClipEyeHeights(player.getEyeHeight());
        double reach = (data.getContext().attrBlockRange > 0.0 ? data.getContext().attrBlockRange : 4.5) + 1.0;
        int[] target = {pos.getX(), pos.getY(), pos.getZ()};
        HitRaycast ray = new HitRaycast();
        HitRaycast.Result result = ray.testBlock(world, player.getX(), player.getY(), player.getZ(), eyes, target, points);
        if (result == HitRaycast.Result.UNKNOWN) {
            return true;
        }
        int[] wall = ray.getLastBlocker();
        if (result == HitRaycast.Result.BLOCKED) {
            dev.prisma.ac.math.Vec2f look = data.getRotation();
            if (new HitRaycast().testLook(world, player.getX(), player.getY(), player.getZ(), eyes, target,
                    java.util.Collections.singletonList(new float[]{look.getX(), look.getY()}), reach)
                    == HitRaycast.Result.VISIBLE) {
                result = HitRaycast.Result.VISIBLE;
            }
        }
        boolean blocked = result == HitRaycast.Result.BLOCKED;
        int ping = Math.max(0, player.connection == null ? 0 : player.connection.latency());
        if (blocked && wall != null && data.blockChangedRecently(wall[0], wall[1], wall[2], ping + 300L)) {
            return true;
        }
        double dx = pos.getX() + 0.5 - player.getX();
        double dy = pos.getY() + 0.5 - player.getEyeY();
        double dz = pos.getZ() + 0.5 - player.getZ();
        String name = FabricBlockWorld.blockName(player.level().getBlockState(pos));
        data.getHandNoClipCheck().onBlockInteract(blocked, name,
                wall == null ? "?" : world.blockName(wall[0], wall[1], wall[2]), Math.sqrt(dx * dx + dy * dy + dz * dz));
        return !(blocked && data.getHandNoClipCheck().cancelsThroughWalls());
    }

    /** @return false to deny the use */
    private static boolean onUseItem(ServerPlayer player, InteractionHand hand) {
        PlayerData data = data(player);
        if (data == null || bypass(player)) {
            return true;
        }
        long now = Clock.millis();
        if (data.getMitigation().isUseBlocked(now)) {
            return false;
        }
        ItemStack stack = player.getItemInHand(hand);
        if (stack.is(Items.FIREWORK_ROCKET) && player.isFallFlying()) {
            int flight = 1;
            var fireworks = stack.get(net.minecraft.core.component.DataComponents.FIREWORKS);
            if (fireworks != null) {
                flight = fireworks.flightDuration();
            }
            markFirework(data, 10 * (1 + flight) + 11 + 5);
        }
        return true;
    }

    private static void markFirework(PlayerData data, int ticks) {
        dev.prisma.ac.data.MovementContext c = data.getContext();
        c.fireworkUntil = Math.max(c.fireworkUntil, Clock.millis() + ticks * 50L + Math.max(0, data.getTransactionPing()) + 300L);
    }

    /** @return false to cancel the break */
    private static boolean beforeBreak(ServerPlayer player, BlockPos pos) {
        PlayerData data = data(player);
        if (data == null || bypass(player)) {
            return true;
        }
        if (data.getMitigation().isBreakingBlocked(Clock.millis())) {
            dev.prisma.ac.mitigation.Mitigation.countBlockCancelled(data);
            data.markBlockChange(pos.getX(), pos.getY(), pos.getZ());
            return false;
        }
        return true;
    }

    private static void afterBreak(ServerPlayer player, BlockPos pos) {
        PlayerData data = data(player);
        if (data == null) {
            return;
        }
        data.markBlockChange(pos.getX(), pos.getY(), pos.getZ());
        if (bypass(player) || player.isCreative() || player.isPassenger()) {
            return;
        }
        double scale = data.getContext().attrScale > 0.0 ? data.getContext().attrScale : 1.0;
        double best = Double.MAX_VALUE;
        for (double eye : new double[]{player.getEyeHeight(), 1.62 * scale, 1.27 * scale, 0.4 * scale}) {
            double ex = player.getX();
            double ey = player.getY() + eye;
            double ez = player.getZ();
            double dx = Math.max(Math.max(pos.getX() - ex, 0.0), ex - (pos.getX() + 1.0));
            double dy = Math.max(Math.max(pos.getY() - ey, 0.0), ey - (pos.getY() + 1.0));
            double dz = Math.max(Math.max(pos.getZ() - ez, 0.0), ez - (pos.getZ() + 1.0));
            best = Math.min(best, Math.sqrt(dx * dx + dy * dy + dz * dz));
        }
        double range = data.getContext().attrBlockRange > 0.0 ? data.getContext().attrBlockRange : 4.5;
        data.getBreakCheck().onBreak(pos.getX(), pos.getY(), pos.getZ(), best, range);
        data.getNukerCheck().onBreakCounted();
    }

    /**
     * From the BlockItem mixin, before a placement the game accepts: false cancels it (mitigation, air place).
     * The block clicked is still in the world here: the clicked one itself when it is replaced (grass, snow).
     */
    public static boolean beforePlace(ServerPlayer player, BlockPos placed, Direction clickedFace, boolean replaced,
                                      String itemName) {
        PlayerData data = data(player);
        if (data == null || bypass(player)) {
            return true;
        }
        if (data.getMitigation().isPlacingBlocked(Clock.millis())) {
            dev.prisma.ac.mitigation.Mitigation.countBlockCancelled(data);
            data.markBlockChange(placed.getX(), placed.getY(), placed.getZ());
            return false;
        }
        if (player.isCreative() || itemName.equals("LILY_PAD") || itemName.equals("FROGSPAWN")) {
            return true; // lily pads and frogspawn are placed on water: their vanilla way
        }
        // air place: the vanilla client places only against a face its ray hit, and the ray passes air and liquids
        BlockPos against = replaced ? placed : placed.relative(clickedFace.getOpposite());
        String againstType = FabricBlockWorld.blockName(player.level().getBlockState(against));
        boolean air = againstType.equals("AIR") || againstType.equals("CAVE_AIR") || againstType.equals("VOID_AIR");
        boolean liquid = againstType.equals("WATER") || againstType.equals("LAVA")
                || againstType.equals("BUBBLE_COLUMN");
        if (!air && !liquid) {
            data.getAirPlaceCheck().onPlace(false, "");
            return true;
        }
        // the support has just changed (broken in the same tick, fallen, exploded): the client may still see it
        int ping = Math.max(0, player.connection == null ? 0 : player.connection.latency());
        if (data.blockChangedRecently(against.getX(), against.getY(), against.getZ(), ping + 300L)) {
            return true;
        }
        data.getAirPlaceCheck().onPlace(true, (air ? dev.prisma.ac.gui.Lang.t("aria", "air")
                : dev.prisma.ac.gui.Lang.t("liquido", "liquid")) + " (" + againstType.toLowerCase(java.util.Locale.ROOT) + ")");
        if (mod.settings().getCheckValue("airplace", "cancel", 1.0) >= 0.5) {
            data.markBlockChange(placed.getX(), placed.getY(), placed.getZ());
            return false;
        }
        return true;
    }

    /** From the BlockItem mixin, after a successful placement (as the plugin's onPlace). */
    public static void afterPlace(ServerPlayer player, BlockPos placedPos, Direction clickedFace, InteractionHand hand,
                                  boolean replaced) {
        PlayerData data = data(player);
        if (data == null || bypass(player)) {
            return;
        }
        ServerLevel level = player.level();
        data.markBlockChange(placedPos.getX(), placedPos.getY(), placedPos.getZ());
        if (FabricBlockWorld.blockName(level.getBlockState(placedPos)).equals("RESPAWN_ANCHOR")) {
            data.getAutoAnchorCheck().onOwnAnchorPlaced(placedPos.getX(), placedPos.getY(), placedPos.getZ());
        }
        BlockPos against = replaced ? placedPos : placedPos.relative(clickedFace.getOpposite());
        if (against.equals(placedPos)) {
            return; // the clicked block was replaced (grass, snow): no face to judge
        }
        // the face of the placed block toward the block against (Bukkit's placed.getFace(against))
        Direction face = clickedFace.getOpposite();
        Vec3 look = player.getLookAngle();
        double cos = (look.x * face.getStepX() + look.y * face.getStepY() + look.z * face.getStepZ()) / look.length();
        double angle = Math.toDegrees(Math.acos(Math.max(-1.0, Math.min(1.0, cos))));
        double offsetX = Math.abs(player.getX() - against.getX());
        double offsetZ = Math.abs(player.getZ() - against.getZ());
        boolean sneakBorder = switch (face) {
            case EAST -> offsetX > 0.28 && offsetX < 0.305;
            case WEST -> offsetX > 1.28 && offsetX < 1.305;
            case NORTH -> offsetZ > 1.28 && offsetZ < 1.305;
            case SOUTH -> offsetZ > 0.28 && offsetZ < 0.305;
            default -> false;
        };
        PlaceInfo info = new PlaceInfo(angle, player.isSprinting(), player.isShiftKeyDown(), !player.onGround(),
                data.movedWithin(1000L) || data.isMovingHorizontally(), sneakBorder);
        double scale = data.getContext().attrScale > 0.0 ? data.getContext().attrScale : 1.0;
        double[] eyes = {1.62 * scale, 1.27 * scale, 0.4 * scale};
        Direction clicked = clickedFace;
        double[] cursor = null;
        PlayerData.Interaction interaction = data.getLastInteraction();
        if (interaction != null && interaction.x == against.getX() && interaction.y == against.getY()
                && interaction.z == against.getZ() && Clock.millis() - interaction.at < 250L) {
            if (interaction.face != null) {
                clicked = Direction.valueOf(interaction.face);
            }
            if (interaction.point != null) {
                cursor = new double[]{interaction.point[0] - against.getX(), interaction.point[1] - against.getY(),
                        interaction.point[2] - against.getZ()};
            }
        }
        BlockState againstState = level.getBlockState(against);
        VoxelShape outline = againstState.getShape(level, against);
        double[] box;
        if (outline.isEmpty()) {
            box = new double[]{against.getX(), against.getY(), against.getZ(), against.getX() + 1.0,
                    against.getY() + 1.0, against.getZ() + 1.0};
        } else {
            AABB b = outline.bounds().move(against);
            box = new double[]{b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ};
        }
        String againstName = FabricBlockWorld.blockName(againstState);
        boolean extended = againstName.contains("FENCE") || againstName.contains("WALL")
                || againstName.contains("LECTERN") || againstName.contains("SCAFFOLDING")
                || box[4] - against.getY() > 1.0001;
        double range = data.getContext().attrBlockRange > 0.0 ? data.getContext().attrBlockRange : 4.5;
        String placedName = FabricBlockWorld.blockName(level.getBlockState(placedPos));
        info.withGeometry(player.getX(), player.getY(), player.getZ(), eyes, box, clicked.getStepX(),
                clicked.getStepY(), clicked.getStepZ(), cursor, extended, range, data.getLastMoveX(),
                data.getLastMoveZ(), player.getYRot(), placedName.equals("SCAFFOLDING"));
        List<AABB> collision = againstState.getCollisionShape(level, against).toAabbs();
        boolean fullCube = collision.size() == 1 && Math.abs(collision.get(0).getXsize() - 1.0) < 1.0e-6
                && Math.abs(collision.get(0).getYsize() - 1.0) < 1.0e-6
                && Math.abs(collision.get(0).getZsize() - 1.0) < 1.0e-6;
        info.withFullCube(fullCube);
        info.withIrregularShape(collision.size() > 1);
        int tapeHand = hand == InteractionHand.OFF_HAND ? TickTape.OFF_HAND : TickTape.MAIN_HAND;
        TickTape.UseStamp tape = data.getTickTape().pollUseStamp(against.getX(), against.getY(), against.getZ(), tapeHand);
        data.getScaffoldCheck().stamp(info, against.getX(), against.getY(), against.getZ(), tape);
        info.withTape(tape, placedName.equals("LILY_PAD") || placedName.equals("FROGSPAWN"));
        info.withBlockItem(true); // only BlockItem.place calls in here
        data.handleBlockPlace(info);
        scheduleRotationCheck(data, info, 0);
    }

    private static void scheduleRotationCheck(PlayerData data, PlaceInfo info, int attempt) {
        mod.platform().runSync(() -> {
            boolean done = data.getScaffoldCheck().checkRotation(info, attempt >= 3);
            done &= data.getScaffoldCheck().judgeOrder(info, attempt >= 3);
            if (!done) {
                scheduleRotationCheck(data, info, attempt + 1);
            }
        });
    }

    /** From the inventory mixin (main thread): false cancels a container click or a hand swap (mitigation). */
    public static boolean allowClick(ServerPlayer player) {
        if (frozen(player)) {
            return false;
        }
        PlayerData data = data(player);
        return data == null || bypass(player) || !data.getMitigation().areClicksBlocked(Clock.millis());
    }

    /**
     * From the effect mixin: an effect was added, changed or removed. The server has the new state already
     * and tells the client right after, while the per-tick sample comes only at the end of the tick, so Levitation and
     * Slow Falling are recorded here (no change, nothing recorded).
     */
    public static void onEffectsChanged(ServerPlayer player) {
        PlayerData data = data(player);
        if (data != null) {
            net.minecraft.world.effect.MobEffectInstance levitation = player.getEffect(MobEffects.LEVITATION);
            data.getContext().sampleVerticalEffects(
                    levitation == null ? -1 : Math.max(0, Math.min(255, levitation.getAmplifier())),
                    player.hasEffect(MobEffects.SLOW_FALLING), Clock.millis());
        }
    }

    /**
     * from the entity tracker, right before it sends the player's velocity (a knockback): the walls
     * next to the player now, on the server thread. The tick's sample comes up to 50 ms later, after the knockback
     * movement of a low ping.
     */
    public static void onKnockbackSent(ServerPlayer player) {
        PlayerData data = data(player);
        if (data != null) {
            mod.sampler().sampleWallsNow(player, data, player.getDeltaMovement());
        }
    }

    /** From the totem mixin: the totem of undying saved this player. */
    public static void onTotemPop(ServerPlayer player) {
        PlayerData data = data(player);
        if (data != null) {
            data.getAutoTotemCheck().onTotemPop();
        }
    }

    /**
     * From the totem mixin, when the player dies without a totem in hand: if the autototem test moved it away,
     * the moved totem saves the player as the one in hand would have (the test never costs an honest life).
     *
     * @return true when the player was saved
     */
    public static boolean protectTotem(ServerPlayer player) {
        PlayerData data = data(player);
        if (data == null || !data.getAutoTotemCheck().protectFromDeath()) {
            return false;
        }
        player.setHealth(1.0F);
        player.removeAllEffects();
        player.addEffect(new net.minecraft.world.effect.MobEffectInstance(MobEffects.REGENERATION, 900, 1));
        player.addEffect(new net.minecraft.world.effect.MobEffectInstance(MobEffects.ABSORPTION, 100, 1));
        player.addEffect(new net.minecraft.world.effect.MobEffectInstance(MobEffects.FIRE_RESISTANCE, 800, 0));
        player.level().broadcastEntityEvent(player, (byte) 35); // the totem animation
        data.getAutoTotemCheck().onTotemPop();
        return true;
    }

    /**
     * Right click on a respawn anchor or a crystal placement on obsidian/bedrock (autoanchor, autocrystal).
     *
     * @return false to cancel the click
     */
    private static boolean crystalAnchorClick(ServerPlayer player, PlayerData data, InteractionHand hand,
                                              BlockPos pos) {
        BlockState state = player.level().getBlockState(pos);
        String clicked = FabricBlockWorld.blockName(state);
        String held = FabricPlayerHandle.itemName(player.getItemInHand(hand));
        int tapeHand = hand == InteractionHand.OFF_HAND ? TickTape.OFF_HAND : TickTape.MAIN_HAND;
        if (clicked.equals("RESPAWN_ANCHOR")) {
            int kind = anchorKind(player, state, pos, hand, held);
            TickTape.UseStamp stamp = data.getTickTape().pollUseStamp(pos.getX(), pos.getY(), pos.getZ(), tapeHand);
            return !data.getAutoAnchorCheck().onAnchorClick(stamp, kind, pos.getX(), pos.getY(), pos.getZ());
        }
        if (held.equals("END_CRYSTAL") && (clicked.equals("OBSIDIAN") || clicked.equals("BEDROCK"))) {
            TickTape.UseStamp stamp = data.getTickTape().pollUseStamp(pos.getX(), pos.getY(), pos.getZ(), tapeHand);
            return !data.getAutoCrystalCheck().onPlaceClick(stamp, pos.getX(), pos.getY(), pos.getZ());
        }
        return true;
    }

    /** What this click on the anchor does, as in vanilla (RespawnAnchorBlock.useItemOn / useWithoutItem). */
    private static int anchorKind(ServerPlayer player, BlockState state, BlockPos pos, InteractionHand hand,
                                  String held) {
        boolean mainEmpty = player.getMainHandItem().isEmpty();
        boolean offEmpty = player.getOffhandItem().isEmpty();
        if (player.isShiftKeyDown() && !(mainEmpty && offEmpty)) {
            return dev.prisma.ac.check.combat.AutoAnchorCheck.OTHER; // sneaking with an item: the item is used
        }
        if (!state.hasProperty(net.minecraft.world.level.block.RespawnAnchorBlock.CHARGE)) {
            return dev.prisma.ac.check.combat.AutoAnchorCheck.OTHER;
        }
        int charges = state.getValue(net.minecraft.world.level.block.RespawnAnchorBlock.CHARGE);
        int max = net.minecraft.world.level.block.RespawnAnchorBlock.MAX_CHARGES;
        boolean glowstone = held.equals("GLOWSTONE");
        if (glowstone && charges < max) {
            return dev.prisma.ac.check.combat.AutoAnchorCheck.CHARGE;
        }
        if (hand != InteractionHand.MAIN_HAND) {
            return dev.prisma.ac.check.combat.AutoAnchorCheck.OTHER;
        }
        if (!glowstone && player.getOffhandItem().is(Items.GLOWSTONE) && charges < max) {
            return dev.prisma.ac.check.combat.AutoAnchorCheck.OTHER; // the off hand's glowstone charges it
        }
        if (charges > 0 && !net.minecraft.world.level.block.RespawnAnchorBlock.canSetSpawn(player.level(), pos)) {
            return dev.prisma.ac.check.combat.AutoAnchorCheck.EXPLODE;
        }
        return dev.prisma.ac.check.combat.AutoAnchorCheck.OTHER;
    }

    /**
     * From the end crystal mixin, right before the crystal enters the world: a PING to everyone close enough to
     * hit it arrives just before its spawn, so a hit before their PONG is a blind hit (autocrystal A and F).
     */
    public static void onCrystalPlace(ServerPlayer player, EndCrystal crystal, BlockPos base) {
        PlayerData data = data(player);
        if (data == null) {
            return;
        }
        for (ServerPlayer viewer : player.level().players()) {
            if (viewer.distanceToSqr(crystal) > 24.0 * 24.0) {
                continue;
            }
            PlayerData other = data(viewer);
            if (other != null) {
                other.getTransactions().send();
            }
        }
        data.getAutoCrystalCheck().onCrystalPlaced(crystal.getId(), base.getX(), base.getY(), base.getZ());
    }

    /**
     * From the piston mixin: players near a moving piston (the pushed blocks can end up 12 blocks away) are
     * exempted by the movement checks for a while.
     */
    public static void onPistonMove(ServerLevel level, BlockPos piston, Direction direction) {
        if (mod == null) {
            return;
        }
        double cx = piston.getX() + 0.5 + direction.getStepX() * 6.0;
        double cy = piston.getY() + 0.5 + direction.getStepY() * 6.0;
        double cz = piston.getZ() + 0.5 + direction.getStepZ() * 6.0;
        double radius = 3.5 + 6.0 + 1.0;
        long now = Clock.millis();
        for (ServerPlayer player : level.players()) {
            double dx = player.getX() - cx;
            double dy = player.getY() - cy;
            double dz = player.getZ() - cz;
            if (Math.abs(dx) <= radius && Math.abs(dy) <= radius && Math.abs(dz) <= radius) {
                PlayerData data = data(player);
                if (data != null) {
                    data.getContext().lastPistonAt = now;
                }
            }
        }
    }

    // =====================================================================

    private static double[] noClipEyeHeights(double current) {
        if (current < 1.0) {
            return new double[]{current, 1.27, 1.62};
        }
        if (Math.abs(current - 1.62) < 0.01) {
            return new double[]{1.62, 1.27};
        }
        return new double[]{current, 1.62, 1.27};
    }

    private static double[] eyeHeights(double current) {
        double[] all = {current, 1.62, 1.27, 0.4};
        List<Double> out = new ArrayList<>(4);
        for (double h : all) {
            boolean dup = false;
            for (double o : out) {
                if (Math.abs(o - h) < 0.01) {
                    dup = true;
                }
            }
            if (!dup && h > 0.0) {
                out.add(h);
            }
        }
        double[] result = new double[out.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = out.get(i);
        }
        return result;
    }
}
