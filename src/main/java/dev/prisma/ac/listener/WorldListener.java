package dev.prisma.ac.listener;

import dev.prisma.ac.data.DataManager;
import dev.prisma.ac.data.PlaceInfo;
import dev.prisma.ac.data.PlayerData;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.util.Vector;

/**
 * Events that need the world, hence the MAIN THREAD.
 *
 * Here everything the scaffold needs is computed and passed to the checks
 * as numbers, so the detection logic stays independent of Bukkit.
 */
public final class WorldListener implements Listener {

    private final DataManager dataManager;

    public WorldListener(DataManager dataManager) {
        this.dataManager = dataManager;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlace(BlockPlaceEvent event) {
        Player player = event.getPlayer();
        PlayerData data = dataManager.get(player.getUniqueId());
        if (data == null || player.hasPermission("prisma.bypass")) {
            return;
        }

        Block placed = event.getBlock();
        // 0.12.1: a placement changes the cell even if cancelled (the client had already put the block in its
        // world: a ghost until the resend arrives). Before, the resend itself recorded it; now it is filtered.
        data.markBlockChange(placed.getX(), placed.getY(), placed.getZ());
        Block against = event.getBlockAgainst();
        BlockFace face = placed.getFace(against);
        if (face == null) {
            return;
        }

        // Angle between where the player is looking and the face it placed against.
        Vector normal = new Vector(face.getModX(), face.getModY(), face.getModZ());
        double angle = Math.toDegrees(player.getEyeLocation().getDirection().angle(normal));

        Location location = player.getLocation();
        double offsetX = Math.abs(location.getX() - against.getX());
        double offsetZ = Math.abs(location.getZ() - against.getZ());

        // The edge where you stop while sneaking. The values depend on the side
        // you are building towards, which is why the face is looked at.
        boolean sneakBorder;
        switch (face) {
            case EAST:
                sneakBorder = offsetX > 0.28 && offsetX < 0.305;
                break;
            case WEST:
                sneakBorder = offsetX > 1.28 && offsetX < 1.305;
                break;
            case NORTH:
                sneakBorder = offsetZ > 1.28 && offsetZ < 1.305;
                break;
            case SOUTH:
                sneakBorder = offsetZ > 0.28 && offsetZ < 0.305;
                break;
            default:
                sneakBorder = false;
                break;
        }

        PlaceInfo info = new PlaceInfo(
                angle,
                player.isSprinting(),
                player.isSneaking(),
                !player.isOnGround(),
                // 0.12: before, "!wasOnGroundRecently(0L) || ..." was ALWAYS true
                // (now - lastOnGround < 0 never happens): H also accused anyone who
                // had been standing still on the edge for a while.
                data.movedWithin(1000L) || data.isMovingHorizontally(),
                sneakBorder);

        // v4: the geometry for the Grim-style checks (hidden face,
        // distance, cursor, rotation). The server's position and rotation
        // here are EXACTLY those of the last packet before the
        // placement: the server processes packets in order.
        if (face != org.bukkit.block.BlockFace.SELF) {
            double scale = data.getContext().attrScale > 0.0 ? data.getContext().attrScale : 1.0;
            double[] eyes = {1.62 * scale, 1.27 * scale, 0.4 * scale};
            org.bukkit.block.BlockFace clicked = face.getOppositeFace();
            double[] cursor = null;
            PlayerData.Interaction interaction = data.getLastInteraction();
            if (interaction != null && interaction.x == against.getX() && interaction.y == against.getY()
                    && interaction.z == against.getZ()
                    && dev.prisma.ac.util.Clock.millis() - interaction.at < 250L) {
                if (interaction.face != null) {
                    clicked = org.bukkit.block.BlockFace.valueOf(interaction.face);
                }
                if (interaction.point != null) {
                    cursor = new double[]{interaction.point[0] - against.getX(),
                            interaction.point[1] - against.getY(), interaction.point[2] - against.getZ()};
                }
            }
            org.bukkit.util.BoundingBox outline = against.getBoundingBox();
            double[] box;
            if (outline == null || outline.getVolume() <= 0.0) {
                box = new double[]{against.getX(), against.getY(), against.getZ(),
                        against.getX() + 1.0, against.getY() + 1.0, against.getZ() + 1.0};
            } else {
                box = new double[]{outline.getMinX(), outline.getMinY(), outline.getMinZ(),
                        outline.getMaxX(), outline.getMaxY(), outline.getMaxZ()};
            }
            String againstName = against.getType().name();
            boolean extended = againstName.contains("FENCE") || againstName.contains("WALL")
                    || againstName.contains("LECTERN") || againstName.contains("SCAFFOLDING")
                    || box[4] - against.getY() > 1.0001;
            double range = data.getContext().attrBlockRange > 0.0 ? data.getContext().attrBlockRange : 4.5;
            info.withGeometry(location.getX(), location.getY(), location.getZ(), eyes, box,
                    clicked.getModX(), clicked.getModY(), clicked.getModZ(), cursor, extended, range,
                    data.getLastMoveX(), data.getLastMoveZ(), location.getYaw(),
                    placed.getType().name().equals("SCAFFOLDING"));
            // 0.12: M, N and R only apply against a full cube, C against a single collision box
            info.withFullCube(isFullCube(against));
            info.withIrregularShape(collisionBoxes(against) > 1);
        }
        // 0.12: the packet of this click on the TickTape (delivered on every
        // right-click, hence exact) for B, Q, R, M, N and for the order within the
        // tick (J, K, L, O, P). Without it, the old per-position queue.
        int hand = event.getHand() == org.bukkit.inventory.EquipmentSlot.OFF_HAND
                ? dev.prisma.ac.data.TickTape.OFF_HAND : dev.prisma.ac.data.TickTape.MAIN_HAND;
        dev.prisma.ac.data.TickTape.UseStamp tape =
                data.getTickTape().pollUseStamp(against.getX(), against.getY(), against.getZ(), hand);
        // v8: the packet that caused this placement (for B and I).
        data.getScaffoldCheck().stamp(info, against.getX(), against.getY(), against.getZ(), tape);
        String placedName = placed.getType().name();
        // (anchors are now judged by the scaffold like any block: autoanchor
        // only looks at charging and explosion)
        info.withTape(tape, placedName.equals("LILY_PAD") || placedName.equals("FROGSPAWN"));
        // 0.12: custom blocks placed by a plugin with any item
        // in hand (Oraxen: paper): the client did not predict it, K and O do not apply
        org.bukkit.inventory.ItemStack inHand = event.getItemInHand();
        info.withBlockItem(inHand != null && inHand.getType().isBlock());
        data.handleBlockPlace(info);
        // B, Q, R (rotation) and J, K, L, O, P (packet order) are
        // judged once the click's tick is closed, usually one tick later.
        scheduleRotationCheck(data, info, 0);
    }

    /**
     * 0.12: the block is a full 1x1x1 cube (a single full collision
     * box). Stairs, slabs, soul sand, honey: no. For these
     * blocks the crosshair shape matches the collision shape.
     */
    /** How many boxes the block's collision shape has (0 if unknown or empty). */
    private static int collisionBoxes(Block block) {
        try {
            return block.getCollisionShape().getBoundingBoxes().size();
        } catch (Throwable error) {
            return 0;
        }
    }

    private static boolean isFullCube(Block block) {
        try {
            java.util.Collection<org.bukkit.util.BoundingBox> boxes = block.getCollisionShape().getBoundingBoxes();
            if (boxes.size() != 1) {
                return false;
            }
            org.bukkit.util.BoundingBox b = boxes.iterator().next();
            double e = 1.0e-6;
            return Math.abs(b.getWidthX() - 1.0) < e && Math.abs(b.getHeight() - 1.0) < e
                    && Math.abs(b.getWidthZ() - 1.0) < e;
        } catch (Throwable error) {
            return false;
        }
    }

    /**
     * v8: B is judged when the click's tick is closed. Usually one tick
     * is enough; if the rotation is still on its way it retries, up to 4 ticks,
     * then it judges with what is there.
     */
    private static void scheduleRotationCheck(PlayerData data, PlaceInfo info, int attempt) {
        org.bukkit.Bukkit.getScheduler().runTaskLater(dev.prisma.ac.PrismaPlugin.getInstance(), () -> {
            boolean done = data.getScaffoldCheck().checkRotation(info, attempt >= 3);
            done &= data.getScaffoldCheck().judgeOrder(info, attempt >= 3);
            if (!done) {
                scheduleRotationCheck(data, info, attempt + 1);
            }
        }, 1L);
    }

    /**
     * A player's hit landed. Here the distance can be measured
     * and the raycast done, which would be forbidden from the packet thread.
     *
     * Priority HIGH (no longer MONITOR): this way, if the hit went
     * through a wall, it can be CANCELLED before it does damage. A
     * vanilla client cannot send that hit, so cancelling it does not
     * take anything away from any honest player (the raycast is deliberately generous).
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onAttack(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Player)) {
            return;
        }
        Player player = (Player) event.getDamager();
        PlayerData data = dataManager.get(player.getUniqueId());
        if (data == null || player.hasPermission("prisma.bypass")) {
            return;
        }

        // 0.12.1: multiaction A, the hit while using an item (LiquidBounce MultiActions, KillAura with AutoBlock).
        // Here, while the server processes the hit packet: the "in use" state is the one at this point of the
        // queue, after any release sent before.
        if (event.getCause() == org.bukkit.event.entity.EntityDamageEvent.DamageCause.ENTITY_ATTACK) {
            boolean using = player.isHandRaised();
            if (data.getMultiActionCheck().onAttack(using, data.getContext().usingSince, data.getLastUseItemAt(),
                    dev.prisma.ac.util.Clock.millis(),
                    using ? dev.prisma.ac.compat.BukkitPlayerHandle.itemInUse(player) : "")) {
                event.setCancelled(true);
                return;
            }
        }

        // v9.3: mace hit with the fake fall. The fall that counts for
        // the mace is the server's at this instant (the bonus is already
        // computed, the reset comes after the damage).
        if (event.getCause() != org.bukkit.event.entity.EntityDamageEvent.DamageCause.ENTITY_SWEEP_ATTACK) {
            org.bukkit.inventory.ItemStack hand = player.getInventory().getItemInMainHand();
            if (hand != null && "MACE".equals(hand.getType().name()) && !player.isGliding()) {
                double legit = data.getMaceCheck().judgeSmash(event.getEntity().getEntityId(),
                        player.getFallDistance());
                if (!Double.isNaN(legit)) {
                    event.setCancelled(true);
                    // The real fall: no further smash hits and no
                    // fall damage invented on landing.
                    player.setFallDistance((float) legit);
                    return;
                }
            }
        }

        Location eye = player.getEyeLocation();
        org.bukkit.entity.Entity victim = event.getEntity();
        Location target = victim.getLocation();

        // Minimum distance among the target's recent positions: roughly
        // compensates for the fact that the client hit where it SAW the target,
        // a few tens of milliseconds ago.
        double raw = eye.distance(target);
        double best = raw;
        int targetId = victim.getEntityId();
        double width = victim.getWidth();
        double height = victim.getHeight();
        if (!(victim instanceof Player) && victim instanceof org.bukkit.entity.LivingEntity) {
            // 0.12: the mob's real box for the replica (lockpoint, reaction, hitbox)
            dev.prisma.ac.data.ClientEntityView.noteMobDimensions(targetId, width, height,
                    dev.prisma.ac.util.Clock.millis());
        }
        java.util.List<double[]> boxes = new java.util.ArrayList<>(9);
        org.bukkit.util.BoundingBox now = victim.getBoundingBox();
        if (now != null) {
            boxes.add(new double[]{now.getMinX(), now.getMinY(), now.getMinZ(),
                    now.getMaxX(), now.getMaxY(), now.getMaxZ()});
        }
        for (double[] past : data.getTargetHistory()) {
            // Only the samples of THIS entity: otherwise the distance of a
            // previous, closer target skewed everything.
            if (past == null || (int) past[0] != targetId) {
                continue;
            }
            double dx = past[1] - eye.getX();
            double dy = past[2] - eye.getY();
            double dz = past[3] - eye.getZ();
            best = Math.min(best, Math.sqrt(dx * dx + dy * dy + dz * dz));
            // past[2] is the vertical CENTER of the target.
            boxes.add(new double[]{past[1] - width / 2, past[2] - height / 2, past[3] - width / 2,
                    past[1] + width / 2, past[2] + height / 2, past[3] + width / 2});
        }

        // HAND NO CLIP (hits). The sword's "sweep" hit strikes whoever
        // is around without any raycast, even behind a block: excluded.
        String visibility = "UNKNOWN";
        String blocker = "";
        if (event.getCause() != org.bukkit.event.entity.EntityDamageEvent.DamageCause.ENTITY_SWEEP_ATTACK) {
            // For players the tick-by-tick positions within the attacker's ping
            // are used: before, the last 800 ms were always used, and a
            // target visible even just a moment before hiding
            // behind the wall "acquitted" all the hits through the wall.
            java.util.List<double[]> seen = boxes;
            if (victim instanceof Player) {
                long window = Math.max(0, player.getPing()) + 250L;
                seen = dev.prisma.ac.PrismaPlugin.getInstance().getEntityHistory()
                        .boxesWithin(victim.getEntityId(), window);
                if (now != null) {
                    seen.add(new double[]{now.getMinX(), now.getMinY(), now.getMinZ(),
                            now.getMaxX(), now.getMaxY(), now.getMaxZ()});
                }
            }
            Location feet = player.getLocation();
            dev.prisma.ac.math.Vec2f look = data.getRotation();
            dev.prisma.ac.check.combat.HitRaycast ray = new dev.prisma.ac.check.combat.HitRaycast();
            dev.prisma.ac.check.combat.HitRaycast.Result result = ray.testEntity(
                    new dev.prisma.ac.compat.BukkitBlockWorld(player.getWorld()),
                    feet.getX(), feet.getY(), feet.getZ(), noClipEyeHeights(player.getEyeHeight()), seen,
                    look.getX(), look.getY());
            Block wall = dev.prisma.ac.compat.BukkitBlockWorld.blockAt(player.getWorld(), ray.getLastBlocker());
            if (result == dev.prisma.ac.check.combat.HitRaycast.Result.BLOCKED && wall != null
                    && data.blockChangedRecently(wall.getX(), wall.getY(), wall.getZ(),
                    Math.max(0, player.getPing()) + 300L)) {
                // The wall has just appeared: the client may not have seen it yet.
                result = dev.prisma.ac.check.combat.HitRaycast.Result.UNKNOWN;
            }
            visibility = result.name();
            if (wall != null) {
                blocker = wall.getType().name();
            }
            if (result == dev.prisma.ac.check.combat.HitRaycast.Result.BLOCKED
                    && data.getHandNoClipCheck().cancelsThroughWalls()) {
                event.setCancelled(true);
            }
        }

        // 0.12: the End crystal is a stationary 2x2x2 box. The real
        // reach goes from the eyes to the nearest point of the box (the client
        // hits within 3 blocks of there): measured at the feet, an honest hit
        // at the edge reached ~4 blocks and triggered reach A, with hits
        // cancelled for 3 s. autocrystal D also judges it with the client's crosshair.
        if (victim instanceof org.bukkit.entity.EnderCrystal && now != null) {
            double cx = Math.max(now.getMinX(), Math.min(eye.getX(), now.getMaxX()));
            double cy = Math.max(now.getMinY(), Math.min(eye.getY(), now.getMaxY()));
            double cz = Math.max(now.getMinZ(), Math.min(eye.getZ(), now.getMaxZ()));
            best = Math.sqrt((cx - eye.getX()) * (cx - eye.getX()) + (cy - eye.getY()) * (cy - eye.getY())
                    + (cz - eye.getZ()) * (cz - eye.getZ()));
        }

        dev.prisma.ac.data.AttackInfo info = new dev.prisma.ac.data.AttackInfo(
                best, raw,
                !"BLOCKED".equals(visibility),
                data.getTransactionPing(),
                visibility, blocker);

        // --- crit declared by the server (null if the API is missing) ---
        info.setCritical(dev.prisma.ac.compat.Compat.critical(event));

        // --- did the view pass through the hitbox? (hitbox check) ---
        // v9: judged when the rotation of the hit's tick has arrived
        // (often a moment AFTER the hit itself), see judgeHitboxLater.
        // 0.12: mobs too (the client replica tracks them, see EntityTrackListener)
        if (victim instanceof org.bukkit.entity.LivingEntity
                && event.getCause() != org.bukkit.event.entity.EntityDamageEvent.DamageCause.ENTITY_SWEEP_ATTACK) {
            judgeHitboxLater(player, data, (org.bukkit.entity.LivingEntity) victim);
        }

        data.handleAttackContext(info);
    }

    /**
     * How much the view misses the target's hitbox, in the most
     * favorable case: {with the small rounding margin, exact}. null if
     * not judgeable.
     *
     * v9: real time window (see HitboxResolver) and rotations chosen with the
     * order number taken when the hit arrived, not "the last four".
     */
    private void judgeHitboxLater(Player player, PlayerData data, org.bukkit.entity.LivingEntity victim) {
        PlayerData.AttackStamp stamp = data.findAttackStamp(victim.getEntityId());
        if (stamp == null || stamp.displayCenters == null || stamp.displayCenters.isEmpty()) {
            // old client (no tick end), stalled transactions or target
            // never seen by the client: not judged
            return;
        }
        // Target on a vehicle (or just dismounted): the server does not send its
        // position, the client draws it on the vehicle. Not reconstructible.
        PlayerData victimData = victim instanceof Player ? dataManager.get(victim.getUniqueId()) : null;
        if (victim.isInsideVehicle() || (victimData != null
                && (victimData.teleportSentRecently() // 0.12.1: the attacker sees it after HIS ping
                || dev.prisma.ac.util.Clock.millis() - victimData.getContext().lastVehicleAt < 1500L))) {
            return;
        }
        // Dimensions: the current ones, with the maximum height of the last
        // second (sneaking changes the height from 1.8 to 1.5).
        double width = victim.getWidth();
        double height = victim.getHeight();
        dev.prisma.ac.data.EntityHistory history = dev.prisma.ac.PrismaPlugin.getInstance().getEntityHistory();
        for (double[] b : history.boxesWithin(victim.getEntityId(), 1000L)) {
            height = Math.max(height, b[4] - b[1]);
            width = Math.max(width, b[3] - b[0]);
        }
        final java.util.List<double[]> boxes = new java.util.ArrayList<>(stamp.displayCenters.size());
        for (double[] c : stamp.displayCenters) {
            boxes.add(new double[]{c[0] - width / 2.0, c[1], c[2] - width / 2.0,
                    c[0] + width / 2.0, c[1] + height, c[2] + width / 2.0});
        }
        // Position and eyes of NOW: the server processes packets in
        // order, so it is the position the client hit from.
        final Location feet = player.getLocation();
        final double[] eyes = eyeHeights(player.getEyeHeight());
        final double expand = dev.prisma.ac.PrismaPlugin.getInstance().getSettings()
                .getCheckValue("hitbox", "expand", 0.03);
        withActionRotation(data, stamp.rotationSeq, stamp.clientTick, 0, rotations -> {
            if (rotations.isEmpty()) {
                return;
            }
            double withMargin = dev.prisma.ac.check.combat.HitboxResolver.miss(feet.getX(), feet.getY(),
                    feet.getZ(), eyes, rotations, boxes, expand, 7.0);
            if (withMargin == Double.MAX_VALUE) {
                return;
            }
            double exact = withMargin <= 0.0 && expand > 0.0
                    ? dev.prisma.ac.check.combat.HitboxResolver.miss(feet.getX(), feet.getY(), feet.getZ(),
                    eyes, rotations, boxes, 0.0, 7.0)
                    : withMargin + expand;
            data.getHitboxCheck().judge(withMargin, exact);
        });
    }

    /**
     * 0.12.1: handnoclip B for left clicks. The real ray of every recent click on the block, one at a time,
     * each with the rotation of its tick and the eyes at the position it started from (the stamp carries it;
     * without it, the current one). If even one reached the block without walls, the block was under the
     * crosshair: no flag. Flag only if at least one ray reaches the block AFTER a wall (a ray that does not pass
     * through the block at all does not prove a wall in between).
     */
    private static void judgeClicks(PlayerData data, org.bukkit.World world, java.util.List<long[]> clicks, int index,
                                    double[] eyes, Block clicked, double reach, double fx, double fy, double fz,
                                    Block pointsWall, long changedWindow, String targetName, double distance,
                                    Block firstWall) {
        String where = " (" + clicked.getX() + "," + clicked.getY() + "," + clicked.getZ() + ")";
        if (index >= clicks.size()) {
            if (firstWall == null) {
                data.debug("&7handnoclip B: " + targetName.toLowerCase() + where + dev.prisma.ac.gui.Lang.t(" scavato fuori dallo sguardo di ", " dug outside the line of sight of ")
                        + clicks.size() + dev.prisma.ac.gui.Lang.t(" click: non giudicato", " clicks: not judged"));
                return;
            }
            if (data.blockChangedRecently(firstWall.getX(), firstWall.getY(), firstWall.getZ(), changedWindow)
                    || data.getNukerCheck().dugRecently(firstWall.getX(), firstWall.getY(), firstWall.getZ(),
                    changedWindow + 1700L)) {
                return;
            }
            data.getHandNoClipCheck().onBlockInteract(true, targetName + where, firstWall.getType().name() + " ("
                    + firstWall.getX() + "," + firstWall.getY() + "," + firstWall.getZ() + ")", distance);
            return;
        }
        long[] s = clicks.get(index);
        double[] from = dev.prisma.ac.check.world.NukerCheck.stampPosition(s);
        final double ox = from != null ? from[0] : fx;
        final double oy = from != null ? from[1] : fy;
        final double oz = from != null ? from[2] : fz;
        withActionRotation(data, (int) s[3], s[4], 0, rotations -> {
            if (rotations.isEmpty()) {
                judgeClicks(data, world, clicks, index + 1, eyes, clicked, reach, fx, fy, fz, pointsWall,
                        changedWindow, targetName, distance, firstWall);
                return;
            }
            dev.prisma.ac.check.combat.HitRaycast exact = new dev.prisma.ac.check.combat.HitRaycast();
            dev.prisma.ac.check.combat.HitRaycast.Result r = exact.testLook(
                    new dev.prisma.ac.compat.BukkitBlockWorld(world), ox, oy, oz, eyes,
                    dev.prisma.ac.compat.BukkitBlockWorld.coords(clicked), rotations, reach);
            if (r == dev.prisma.ac.check.combat.HitRaycast.Result.VISIBLE) {
                data.getHandNoClipCheck().onBlockInteract(false, targetName, "?", distance);
                return;
            }
            Block wallNow = null;
            if (r == dev.prisma.ac.check.combat.HitRaycast.Result.BLOCKED) {
                wallNow = exact.getLastBlocker() != null
                        ? dev.prisma.ac.compat.BukkitBlockWorld.blockAt(world, exact.getLastBlocker()) : pointsWall;
            }
            judgeClicks(data, world, clicks, index + 1, eyes, clicked, reach, fx, fy, fz, pointsWall, changedWindow,
                    targetName, distance, firstWall != null ? firstWall : wallNow);
        });
    }

    /**
     * v9: the rotation of an action (hit, dig) is that of the movement
     * of the SAME client tick, which arrives right after the action. The main
     * thread handles the action as soon as it arrives, often before that movement:
     * it retries every tick, up to 4, then judges with what is there.
     */
    private static void withActionRotation(PlayerData data, int seq, long tick, int attempt,
                                           java.util.function.Consumer<java.util.List<float[]>> then) {
        java.util.List<float[]> rotations = data.rotationsForAction(seq, tick, attempt >= 4);
        if (rotations == null) {
            org.bukkit.Bukkit.getScheduler().runTaskLater(dev.prisma.ac.PrismaPlugin.getInstance(),
                    () -> withActionRotation(data, seq, tick, attempt + 1, then), 1L);
            return;
        }
        then.accept(rotations);
    }

    /**
     * HAND NO CLIP (blocks): opening a chest, using a door or a button,
     * digging or placing against a block THROUGH a wall. Priority LOW:
     * if the click is impossible it is cancelled before the other plugins (and the
     * server) open the chest.
     */
    @EventHandler(priority = EventPriority.LOW)
    public void onBlockInteract(org.bukkit.event.player.PlayerInteractEvent event) {
        org.bukkit.event.block.Action action = event.getAction();
        if (action != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK
                && action != org.bukkit.event.block.Action.LEFT_CLICK_BLOCK) {
            return;
        }
        Block clicked = event.getClickedBlock();
        Player player = event.getPlayer();
        if (clicked == null || player.getGameMode() == org.bukkit.GameMode.SPECTATOR) {
            return;
        }
        PlayerData data = dataManager.get(player.getUniqueId());
        if (data == null || player.hasPermission("prisma.bypass")) {
            return;
        }
        if (action == org.bukkit.event.block.Action.LEFT_CLICK_BLOCK && player.isHandRaised()) {
            // 0.12.1: multiaction B, digging while using an item (alert only: cancelling it would leave a ghost
            // block for the client)
            data.getMultiActionCheck().onDigStart(true, data.getContext().usingSince, data.getLastUseItemAt(),
                    dev.prisma.ac.util.Clock.millis(), dev.prisma.ac.compat.BukkitPlayerHandle.itemInUse(player));
        }
        if (action == org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) {
            // v4: the clicked point and face, for the scaffold (cursor).
            double[] point = null;
            Location at = dev.prisma.ac.compat.Compat.interactionPoint(event);
            if (at != null) {
                point = new double[]{at.getX(), at.getY(), at.getZ()};
            }
            data.setLastInteraction(new PlayerData.Interaction(clicked.getX(), clicked.getY(), clicked.getZ(),
                    event.getBlockFace().name(), point, dev.prisma.ac.util.Clock.millis()));
        }

        java.util.List<double[]> points = new java.util.ArrayList<>(8);
        // The exact clicked point declared by the client. It is the real vanilla
        // test: the ray from there to the eyes must be clear.
        Location clickedPoint = dev.prisma.ac.compat.Compat.interactionPoint(event);
        if (clickedPoint != null) {
            points.add(new double[]{clickedPoint.getX(), clickedPoint.getY(), clickedPoint.getZ()});
        }
        BlockFace face = event.getBlockFace();
        int mx = face == null ? 0 : face.getModX();
        int my = face == null ? 0 : face.getModY();
        int mz = face == null ? 0 : face.getModZ();
        points.addAll(dev.prisma.ac.check.combat.HitRaycast.facePoints(clicked.getX(), clicked.getY(), clicked.getZ(),
                mx, my, mz));

        Location feet = player.getLocation();
        final double[] eyes = noClipEyeHeights(player.getEyeHeight());
        final double reach = (data.getContext().attrBlockRange > 0.0 ? data.getContext().attrBlockRange : 4.5) + 1.0;
        dev.prisma.ac.check.combat.HitRaycast ray = new dev.prisma.ac.check.combat.HitRaycast();
        dev.prisma.ac.compat.BukkitBlockWorld blockWorld = new dev.prisma.ac.compat.BukkitBlockWorld(player.getWorld());
        dev.prisma.ac.check.combat.HitRaycast.Result result = ray.testBlock(blockWorld,
                feet.getX(), feet.getY(), feet.getZ(), eyes, dev.prisma.ac.compat.BukkitBlockWorld.coords(clicked), points);
        if (result == dev.prisma.ac.check.combat.HitRaycast.Result.UNKNOWN) {
            return;
        }
        final Block wall = dev.prisma.ac.compat.BukkitBlockWorld.blockAt(player.getWorld(), ray.getLastBlocker());
        if (result == dev.prisma.ac.check.combat.HitRaycast.Result.BLOCKED) {
            // 0.12.1: the view of the last rotation received (if in the click's tick the player did not
            // turn, it is exactly the click's one): if its ray reaches the block without walls, it was visible
            dev.prisma.ac.math.Vec2f look = data.getRotation();
            if (new dev.prisma.ac.check.combat.HitRaycast().testLook(blockWorld, feet.getX(), feet.getY(),
                    feet.getZ(), eyes, dev.prisma.ac.compat.BukkitBlockWorld.coords(clicked),
                    java.util.Collections.singletonList(new float[]{look.getX(), look.getY()}),
                    reach) == dev.prisma.ac.check.combat.HitRaycast.Result.VISIBLE) {
                result = dev.prisma.ac.check.combat.HitRaycast.Result.VISIBLE;
            }
        }
        boolean blocked = result == dev.prisma.ac.check.combat.HitRaycast.Result.BLOCKED;
        final long changedWindow = Math.max(0, player.getPing()) + 300L;
        if (blocked && wall != null && data.blockChangedRecently(wall.getX(), wall.getY(), wall.getZ(),
                changedWindow)) {
            return;
        }
        double dx = clicked.getX() + 0.5 - feet.getX();
        double dy = clicked.getY() + 0.5 - (feet.getY() + player.getEyeHeight());
        double dz = clicked.getZ() + 0.5 - feet.getZ();
        final double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
        // 0.12.1: a wall the player has just dug does not count: their client may have already removed it
        // (predicted break) while the server still has it (break rejected, protected zone, lag)
        if (blocked && wall != null && data.getNukerCheck().dugRecently(wall.getX(), wall.getY(), wall.getZ(),
                Math.max(0, player.getPing()) + 2000L)) {
            return;
        }
        // 0.12.1: only RIGHT clicks are cancelled immediately (chests, doors, buttons: chest aura). Cancelling a
        // dig with the fast test (fixed points and last rotation) created ghost blocks: the server did not dig,
        // the client broke the block anyway and removed it from its world, the server sent it back, and
        // meanwhile the following clicks went "through" a wall the client no longer had ("stone
        // usato attraverso oak_planks" while digging fast in a tunnel). Breaking through walls is judged
        // by nuker at the moment of the break, and the mitigation stops the later breaks.
        if (blocked && action == org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK
                && data.getHandNoClipCheck().cancelsThroughWalls()) {
            event.setCancelled(true);
        }
        final String targetName = clicked.getType().name();
        if (blocked && action == org.bukkit.event.block.Action.LEFT_CLICK_BLOCK) {
            // 0.12.1: left click (dig). The client sends the dig BEFORE the tick's movement, so the
            // rotation it aimed with arrives right after: before the flag, its real ray is redone with
            // that one (see withActionRotation). With high CPS in combat, clicks also land on the ground
            // seen edge-on, where the face's fixed points are all covered but the crosshair is not.
            // 0.12.1: ALL the recent clicks on this block, each with ITS rotation and the position it
            // started from (see judgeClicks). Before, a single stamp, the most recent: with high CPS on the same block
            // it could already be the next click's, paired with this one's eyes ("stone usato attraverso
            // oak_planks" while digging in a tunnel and moving the mouse 8 degrees per tick).
            java.util.List<long[]> clicks = data.getNukerCheck().recentClicks(clicked.getX(), clicked.getY(),
                    clicked.getZ(), 1500L);
            if (clicks.isEmpty()) {
                long[] any = data.getNukerCheck().findStamp(clicked.getX(), clicked.getY(), clicked.getZ());
                if (any == null) {
                    // no dig packet: the click was made by the server (adventure), not judged
                    return;
                }
                clicks = java.util.Collections.singletonList(any);
            }
            judgeClicks(data, player.getWorld(), clicks, 0, eyes, clicked, reach, feet.getX(), feet.getY(),
                    feet.getZ(), wall, changedWindow, targetName, distance, null);
            return;
        }
        data.getHandNoClipCheck().onBlockInteract(blocked, targetName,
                wall == null ? "?" : wall.getType().name(), distance);
    }

    /**
     * AIR PLACE: placing a block against air (or against a liquid). The
     * vanilla client only places against the face of a block its
     * ray hit, and the ray passes through air and liquids. Priority
     * HIGH: it is cancelled before the block stays in the world.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onAirPlace(BlockPlaceEvent event) {
        Player player = event.getPlayer();
        if (player.getGameMode() == org.bukkit.GameMode.CREATIVE
                || player.getGameMode() == org.bukkit.GameMode.SPECTATOR) {
            return;
        }
        PlayerData data = dataManager.get(player.getUniqueId());
        if (data == null || player.hasPermission("prisma.bypass")) {
            return;
        }
        Block placed = event.getBlockPlaced();
        Block against = event.getBlockAgainst();
        if (placed == null || against == null) {
            return;
        }
        org.bukkit.inventory.ItemStack item = event.getItemInHand();
        String itemName = item == null || item.getType() == null ? "" : item.getType().name();
        // Lily pads and frogspawn are placed ON WATER: that is their vanilla way.
        if (itemName.equals("LILY_PAD") || itemName.equals("FROGSPAWN")) {
            return;
        }
        boolean samePosition = placed.getX() == against.getX() && placed.getY() == against.getY()
                && placed.getZ() == against.getZ();
        String againstType;
        if (samePosition && itemName.equals("POWDER_SNOW_BUCKET")) {
            // 0.12.1 (found with a Baritone test run): the powder snow bucket is a BlockItem that is placed against a
            // face like the others, but CraftBukkit (as for lily pads and frogspawn) fires the event with the support
            // equal to the placed block and, as "replaced", what was in the cell: air. The real clicked block
            // is the one of the right click just made (PlayerInteractEvent, before this event).
            PlayerData.Interaction click = data.getLastInteraction();
            if (click == null || dev.prisma.ac.util.Clock.millis() - click.at > 1000L) {
                return; // unknown what it was against: not judged
            }
            int where = dev.prisma.ac.check.world.AirPlaceCheck.bucketClick(placed.getX() - click.x,
                    placed.getY() - click.y, placed.getZ() - click.z);
            if (where == 0) {
                // clicked a replaceable block (tall grass...): the event's replaced block is the right one
                org.bukkit.block.BlockState replaced = event.getBlockReplacedState();
                againstType = replaced == null || replaced.getType() == null ? "" : replaced.getType().name();
            } else if (where == 1) {
                against = placed.getWorld().getBlockAt(click.x, click.y, click.z);
                againstType = against.getType() == null ? "" : against.getType().name();
            } else {
                return;
            }
        } else if (samePosition) {
            // The click was on the very position of the new block: it is legal
            // only if there was a replaceable block (tall grass, snow...).
            org.bukkit.block.BlockState replaced = event.getBlockReplacedState();
            againstType = replaced == null || replaced.getType() == null ? "" : replaced.getType().name();
        } else {
            againstType = against.getType() == null ? "" : against.getType().name();
        }
        boolean air = againstType.equals("AIR") || againstType.equals("CAVE_AIR") || againstType.equals("VOID_AIR");
        boolean liquid = againstType.equals("WATER") || againstType.equals("LAVA")
                || againstType.equals("BUBBLE_COLUMN");
        if (!air && !liquid) {
            data.getAirPlaceCheck().onPlace(false, "");
            return;
        }
        // The support block has just changed (broken by the player himself
        // in the same tick, fallen, exploded, updated by the server): the client
        // may still have seen it there. As in Grim, no accusation here.
        long window = Math.max(0, player.getPing()) + 300L;
        if (data.blockChangedRecently(against.getX(), against.getY(), against.getZ(), window)) {
            return;
        }
        if (dev.prisma.ac.PrismaPlugin.getInstance().getSettings()
                .getCheckValue("airplace", "cancel", 1.0) >= 0.5) {
            event.setCancelled(true);
        }
        data.getAirPlaceCheck().onPlace(true, (air ? dev.prisma.ac.gui.Lang.t("aria", "air") : dev.prisma.ac.gui.Lang.t("liquido", "liquid")) + " (" + againstType.toLowerCase() + ")");
    }

    /**
     * AUTO TOTEM, test protection: if during the test the player
     * dies without a totem in hand (the anticheat took it away), they are revived
     * anyway and the check consumes the moved totem. The test must never
     * cost an honest player their life.
     */
    @EventHandler(priority = EventPriority.HIGH)
    public void onResurrectAttempt(org.bukkit.event.entity.EntityResurrectEvent event) {
        if (!(event.getEntity() instanceof Player) || !event.isCancelled()) {
            return;
        }
        PlayerData data = dataManager.get(((Player) event.getEntity()).getUniqueId());
        if (data != null && data.getAutoTotemCheck().protectFromDeath()) {
            event.setCancelled(false);
        }
    }

    /** AUTO TOTEM: the totem actually popped. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onResurrect(org.bukkit.event.entity.EntityResurrectEvent event) {
        if (!(event.getEntity() instanceof Player) || event.isCancelled()) {
            return;
        }
        PlayerData data = dataManager.get(((Player) event.getEntity()).getUniqueId());
        if (data != null) {
            data.getAutoTotemCheck().onTotemPop();
        }
    }

    /**
     * 0.12.1: a CANCELLED break (protected zone, plugin, correction): the client had already removed the block
     * from its world and the server puts it back. Before, the server's resend recorded it; now it is filtered
     * (expectResync).
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onBreakCancelled(org.bukkit.event.block.BlockBreakEvent event) {
        if (!event.isCancelled()) {
            return;
        }
        PlayerData data = dataManager.get(event.getPlayer().getUniqueId());
        if (data != null) {
            Block block = event.getBlock();
            data.markBlockChange(block.getX(), block.getY(), block.getZ());
        }
    }

    /** The player broke a block: the air left behind is "just changed". */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(org.bukkit.event.block.BlockBreakEvent event) {
        Player player = event.getPlayer();
        PlayerData data = dataManager.get(player.getUniqueId());
        if (data != null) {
            Block block = event.getBlock();
            data.markBlockChange(block.getX(), block.getY(), block.getZ());
            if (player.hasPermission("prisma.bypass") || player.getGameMode() == org.bukkit.GameMode.CREATIVE
                    || player.isInsideVehicle()) {
                return;
            }
            // v4 (breaking D): distance from the possible eyes to the broken block.
            Location feet = player.getLocation();
            double scale = data.getContext().attrScale > 0.0 ? data.getContext().attrScale : 1.0;
            double best = Double.MAX_VALUE;
            for (double eye : new double[]{player.getEyeHeight(), 1.62 * scale, 1.27 * scale, 0.4 * scale}) {
                double ex = feet.getX();
                double ey = feet.getY() + eye;
                double ez = feet.getZ();
                double dx = Math.max(Math.max(block.getX() - ex, 0.0), ex - (block.getX() + 1.0));
                double dy = Math.max(Math.max(block.getY() - ey, 0.0), ey - (block.getY() + 1.0));
                double dz = Math.max(Math.max(block.getZ() - ez, 0.0), ez - (block.getZ() + 1.0));
                best = Math.min(best, Math.sqrt(dx * dx + dy * dy + dz * dz));
            }
            double range = data.getContext().attrBlockRange > 0.0 ? data.getContext().attrBlockRange : 4.5;
            data.getBreakCheck().onBreak(block.getX(), block.getY(), block.getZ(), best, range);
            judgeNuker(player, data, block, scale, range);
        }
    }

    /**
     * v9 (nuker): the client's ray redone with the exact rotation of the
     * dig. See NukerCheck.
     *
     * The right rotation may arrive a few ticks later (see
     * withActionRotation), when the block is already gone: that is why the
     * ray does not look for the block but checks whether, BEFORE its cell, there is
     * something else. Position, eyes and block shape are taken now.
     */
    private void judgeNuker(Player player, PlayerData data, Block block, double scale, double range) {
        dev.prisma.ac.check.world.NukerCheck nuker = data.getNukerCheck();
        nuker.onBreakCounted();
        if (data.recentlyTeleported()) {
            return;
        }
        long[] stamp = nuker.findStamp(block.getX(), block.getY(), block.getZ());
        if (stamp == null) {
            // no dig packet for this block: a break by a plugin
            return;
        }
        final Location feet = player.getLocation();
        final org.bukkit.World world = player.getWorld();
        double current = player.getEyeHeight();
        final double[] eyes = current < 1.0
                ? new double[]{current, 0.4 * scale, 1.27 * scale, 1.62 * scale}
                : new double[]{current, 1.27 * scale, 1.62 * scale};
        double minEye = Double.MAX_VALUE;
        double maxEye = -Double.MAX_VALUE;
        for (double e : eyes) {
            minEye = Math.min(minEye, e);
            maxEye = Math.max(maxEye, e);
        }
        // hidden face: against the REAL shape of the block (slabs, carpets,
        // rails...), not against the whole cube
        org.bukkit.util.BoundingBox outline = block.getBoundingBox();
        boolean faceHidden = false;
        if (outline != null && outline.getVolume() > 0.0) {
            faceHidden = dev.prisma.ac.check.world.NukerCheck.faceHidden((int) stamp[6],
                    new double[]{outline.getMinX(), outline.getMinY(), outline.getMinZ(),
                            outline.getMaxX(), outline.getMaxY(), outline.getMaxZ()},
                    feet.getX(), feet.getY(), feet.getZ(), minEye, maxEye, 0.03);
        }
        final boolean hidden = faceHidden;
        final int bx = block.getX();
        final int by = block.getY();
        final int bz = block.getZ();
        final double reach = range + 1.0;
        withActionRotation(data, (int) stamp[3], stamp[4], 0, rotations -> {
            if (rotations.isEmpty()) {
                nuker.onBreakJudged(true, true, null, hidden, bx, by, bz);
                return;
            }
            double[] cube = {bx, by, bz, bx + 1.0, by + 1.0, bz + 1.0};
            boolean hits = false;
            boolean crosses = false;
            boolean unsure = false;
            String blocker = null;
            outer:
            for (float[] rotation : rotations) {
                double[] look = dev.prisma.ac.check.combat.HitboxMath.look(rotation[0], rotation[1]);
                org.bukkit.util.Vector dir = new org.bukkit.util.Vector(look[0], look[1], look[2]);
                for (double eye : eyes) {
                    Location from = new Location(world, feet.getX(), feet.getY() + eye, feet.getZ());
                    double entry = dev.prisma.ac.check.combat.HitRaycast.rayBoxEntry(
                            from.getX(), from.getY(), from.getZ(), look[0], look[1], look[2], cube);
                    if (entry < 0.0 || entry > reach) {
                        continue;
                    }
                    crosses = true;
                    if (!world.isChunkLoaded(bx >> 4, bz >> 4)) {
                        unsure = true;
                        continue;
                    }
                    org.bukkit.util.RayTraceResult hit = world.rayTraceBlocks(from, dir, entry + 0.01,
                            org.bukkit.FluidCollisionMode.NEVER, false);
                    Block first = hit == null ? null : hit.getHitBlock();
                    if (first == null || (first.getX() == bx && first.getY() == by && first.getZ() == bz)
                            || hit.getHitPosition().distance(from.toVector()) >= entry - 1.0e-3) {
                        hits = true; // nothing in front of the block's cell
                        break outer;
                    }
                    if (data.blockChangedRecently(first.getX(), first.getY(), first.getZ(), 1500L)) {
                        unsure = true; // the client may not have seen it yet
                        continue;
                    }
                    blocker = first.getType().name();
                }
            }
            nuker.onBreakJudged(hits, crosses, unsure ? null : blocker, hidden, bx, by, bz);
        });
    }

    /** Eye heights for hand no clip: current, standing, sneaking. */
    private static double[] noClipEyeHeights(double current) {
        if (current < 1.0) {
            // swimming or crawling: it is the only pose in which the low height makes sense
            return new double[]{current, 1.27, 1.62};
        }
        if (Math.abs(current - 1.62) < 0.01) {
            return new double[]{1.62, 1.27};
        }
        return new double[]{current, 1.62, 1.27};
    }

    /** Possible eye heights: the current one, standing, sneaking, crawling. */
    private static double[] eyeHeights(double current) {
        double[] all = {current, 1.62, 1.27, 0.4};
        java.util.List<Double> out = new java.util.ArrayList<>(4);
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

    /**
     * 0.12 (autorespawn): the player has just died. With the gamerule
     * "immediate respawn" the client respawns by itself, without a screen: exempt.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(org.bukkit.event.entity.PlayerDeathEvent event) {
        Player player = event.getEntity();
        PlayerData data = dataManager.get(player.getUniqueId());
        if (data != null) {
            data.getAutoRespawnCheck().onDeath(immediateRespawn(player.getWorld()));
            // the engines stop judging until the respawn packet (Paper can cancel the death: alive)
            if (!(event instanceof org.bukkit.event.Cancellable c && c.isCancelled())) {
                data.getContext().dead = true;
            }
        }
    }

    /**
     * the steps of fishing. On BITE the server has just decided the bite and has not sent
     * anything of it yet (sound, particles and bobber data leave after this event): a marked PING goes out right
     * now, so the client's answer says when it got the bite. The state is read by name: LURED is missing on older
     * servers.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFish(org.bukkit.event.player.PlayerFishEvent event) {
        Player player = event.getPlayer();
        PlayerData data = dataManager.get(player.getUniqueId());
        if (data == null) {
            return;
        }
        dev.prisma.ac.check.world.AutoFishCheck check = data.getAutoFishCheck();
        switch (event.getState().name()) {
            case "BITE" -> {
                if (check.wantsBite()) {
                    boolean main = player.getInventory().getItemInMainHand().getType()
                            == org.bukkit.Material.FISHING_ROD;
                    boolean off = player.getInventory().getItemInOffHand().getType()
                            == org.bukkit.Material.FISHING_ROD;
                    check.onBite(main || off ? data.getTransactions().sendMarker() : 0, main, off);
                }
            }
            case "LURED" -> check.onLured();
            case "FAILED_ATTEMPT" -> check.onMissed();
            case "REEL_IN" -> check.onReelIn();
            default -> check.onFishingOver();
        }
    }

    /** The "immediate respawn" gamerule (the name changes between versions: all of them are tried). */
    @SuppressWarnings("deprecation")
    private static boolean immediateRespawn(org.bukkit.World world) {
        // by reflection: GameRule is a class on Paper and an interface on Spigot, and the constant has two names
        for (String field : new String[]{"DO_IMMEDIATE_RESPAWN", "IMMEDIATE_RESPAWN"}) {
            try {
                Class<?> type = Class.forName("org.bukkit.GameRule");
                Object rule = type.getField(field).get(null);
                Object value = org.bukkit.World.class.getMethod("getGameRuleValue", type).invoke(world, rule);
                if (value instanceof Boolean on) {
                    return on;
                }
            } catch (Throwable ignored) {
                // not in this API
            }
        }
        for (String name : new String[]{"doImmediateRespawn", "immediateRespawn", "immediate_respawn"}) {
            try {
                String value = world.getGameRuleValue(name);
                if (value != null) {
                    return Boolean.parseBoolean(value);
                }
            } catch (Throwable ignored) {
                // unknown name in this version
            }
        }
        return false;
    }

    /**
     * 0.12.1: ignoreCancelled. A cancelled damage (no-PvP zone, region without fall damage) moves nobody,
     * but it still opened 1.5 s of pause for fly, speed and the others: getting hit there was enough. And only
     * damage with knockback opens the full pause; the others (fire, poison, magma) the short one.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player)) {
            return;
        }
        Player player = (Player) event.getEntity();
        PlayerData data = dataManager.get(player.getUniqueId());
        if (data != null) {
            // Knockback changes the vertical: the fly check must stay still.
            long now = dev.prisma.ac.util.Clock.millis();
            if (knocksBack(event)) {
                data.setLastDamage(now);
            } else {
                data.setLastSoftDamage(now);
            }
        }
    }

    /** Hits and projectiles (some people throw them), explosions: they push. Fire, poison, cactus, fall: no. */
    static boolean knocksBack(EntityDamageEvent event) {
        if (event instanceof EntityDamageByEntityEvent) {
            return true;
        }
        EntityDamageEvent.DamageCause cause = event.getCause();
        return cause == EntityDamageEvent.DamageCause.BLOCK_EXPLOSION
                || cause == EntityDamageEvent.DamageCause.ENTITY_EXPLOSION;
    }
}
