package dev.prisma.ac.listener;

import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientEntityAction;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientHeldItemChange;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerAbilities;
import dev.prisma.ac.data.PacketSignal;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import dev.prisma.ac.data.DataManager;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;

import java.util.UUID;

/**
 * The entry point of all the data.
 *
 * On 1.21.11 the packets we care about are:
 *  - PLAYER_ROTATION              (look only)
 *  - PLAYER_POSITION_AND_ROTATION (movement + look)
 *  - PLAYER_POSITION              (movement only, no rotation)
 *  - PLAYER_FLYING                (the movement "keep alive", no change)
 *
 * PacketEvents wraps all four of them in WrapperPlayClientPlayerFlying,
 * so a single wrapper is enough and then we ask whether the rotation changed.
 *
 * IMPORTANT: this code runs on the Netty thread, NOT on the main thread.
 * Never call the Bukkit API from here.
 */
public final class RotationListener extends PacketListenerAbstract {

    private final DataManager dataManager;

    /** 0.12.1: the faces in packet order (down, up, north, south, west, east): the adjacent cell. */
    private static final int[][] FACE_NORMALS = {{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}};

    public RotationListener(DataManager dataManager) {
        super(PacketListenerPriority.LOW);
        this.dataManager = dataManager;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        UUID uuid = event.getUser() == null ? null : event.getUser().getUUID();
        if (uuid == null) {
            return;
        }
        PlayerData data = dataManager.get(uuid);
        if (data == null) {
            return;
        }

        PacketTypeCommon type = event.getPacketType();
        data.getTransactions().setUser(event.getUser());
        // v9.3: the REAL client version (with ViaVersion it can be
        // older than the server's). It is read until it is known.
        if (data.getClientProtocol() < 0) {
            resolveClientVersion(event, data, uuid);
        }
        // 1.9 - 1.21.1: a same-position PosRot closes its tick only if what follows is not the item use it precedes
        if (data.hasPendingPacketTick()) {
            if (type == PacketType.Play.Client.USE_ITEM) {
                data.cancelPendingPacketTick();
            } else {
                data.onPacketTick();
            }
        }

        if (type == PacketType.Play.Client.PONG) {
            // OUR transactions come back. Only ours are cancelled
            // (negative ids that we sent): those of other plugins
            // pass through untouched.
            com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPong pong =
                    new com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPong(event);
            long pongSeq = data.getTransactions().onPong(pong.getId());
            if (pongSeq >= 0L) {
                event.setCancelled(true);
                data.recordPongTick(pongSeq);
                // 0.12: a PONG after an action in the same tick = action outside
                // the tick; and the tick in which the client saw the crystals.
                data.getTickTape().onPong();
                data.getAutoCrystalCheck().onPong(pongSeq);
                // v9.1: the client has seen all the positions sent before
                // this PING: its view of the other players (triggerbot) advances.
                data.getEntityView().setMinRtt(data.getTransactions().minRttMs());
                data.getEntityView().onAck(pongSeq);
                // v9.2: how old what the client has just seen is (backtrack B).
                data.getBacktrackCheck().onAck(data.getTransactions().ackedSentNanos());
                // 0.12: the PONG inside a burst of held-back ticks (blink B)
                data.getBlinkCheck().onPong(data.getTransactions().ackedSentNanos());
                if (pong.getId() == data.getInventoryCheck().getOpenMarker()) {
                    data.getInventoryCheck().onOpenAcked(data.getClientTick());
                }
                // the client got the bite (autofish)
                data.getAutoFishCheck().onPong(pong.getId(), data.getClientTick());
                // 0.12: reply to a PING older than the last confirmed one.
                long newer = data.getTransactions().outOfOrderAgainst();
                if (newer >= 0L) {
                    data.getBadPacketsCheck().onPongOutOfOrder(pongSeq, newer);
                }
                // 0.12.1: reply to a newer PING before the older ones (skipped)
                int skipped = data.getTransactions().skippedByLast();
                if (skipped > 0) {
                    data.getBadPacketsCheck().onPongSkipped(pongSeq, skipped);
                }
            }
            return;
        }

        if (type == PacketType.Play.Client.UPDATE_SIGN) {
            // v10: the reply to the modcheck trap sign must not
            // reach the server (the sign does not exist)
            dev.prisma.ac.platform.Platform plugin = dev.prisma.ac.platform.Platform.get();
            if (plugin != null && plugin.onUpdateSign(event, data)) {
                event.setCancelled(true);
            }
            return;
        }

        if (type == PacketType.Play.Client.TELEPORT_CONFIRM) {
            // v8: the client confirms the teleport and right after sends the
            // new position. That movement is not physics. It only applies to an
            // id we actually sent: the server ignores fake ids,
            // and without this check a client could spam them to
            // pause all the checks.
            int id = new com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientTeleportConfirm(event)
                    .getTeleportId();
            // 0.12.1 (26.3): the confirmation carries the position and the rotation itself, and the client no longer
            // sends a PosRot reply: the next movement is the tick's own
            boolean replyFollows = data.getPhysicsProtocol() < PlayerData.PROTOCOL_26_3;
            if (data.onTeleportConfirm(id)) {
                // 0.12: the PosRot that follows is the reply, not the tick's movement
                data.getTickTape().onTeleportConfirm(replyFollows);
            }
            // 0.12: the movement that follows must carry the imposed rotation (NoRotate). 26.3: the rotation is
            // in the confirmation, which this build (PacketEvents 2.12.1 API) cannot read: not judged
            data.getBadPacketsCheck().onTeleportConfirm(id, replyFollows);
            return;
        }

        if (type == PacketType.Play.Client.STEER_BOAT) {
            // the paddles, sent by the boat's own tick right before its VEHICLE_MOVE: the keys that
            // tick really used (PLAYER_INPUT declares them one tick early)
            com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientSteerBoat steer =
                    new com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientSteerBoat(event);
            dev.prisma.ac.data.MovementContext context = data.getContext();
            context.paddleLeft = steer.isLeftPaddleTurning();
            context.paddleRight = steer.isRightPaddleTurning();
            context.paddleFresh = true;
            return;
        }

        if (type == PacketType.Play.Client.VEHICLE_MOVE) {
            // Inside a vehicle the client does not send ITS position but that
            // of the boat, every tick: it is the only data boat fly touches.
            com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientVehicleMove move =
                    new com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientVehicleMove(event);
            com.github.retrooper.packetevents.util.Vector3d pos = move.getPosition();
            if (pos != null && Double.isFinite(pos.getX()) && Double.isFinite(pos.getY())
                    && Double.isFinite(pos.getZ())) {
                data.handleVehicleMove(pos.getX(), pos.getY(), pos.getZ(), move.getYaw());
                // with /prisma record active, the whole packet and the paddles of its tick
                dev.prisma.ac.platform.Platform plugin = dev.prisma.ac.platform.Platform.get();
                if (plugin != null && plugin.recorder() != null) {
                    plugin.recorder().recordVehicle(data, pos.getX(), pos.getY(), pos.getZ(),
                            move.getYaw(), move.getPitch(), move.isOnGround());
                }
            }
            // The paddles count for one VEHICLE_MOVE only: without a new STEER_BOAT the next one has none
            data.getContext().paddleFresh = false;
            return;
        }

        if (type == PacketType.Play.Client.PLAYER_ROTATION
                || type == PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION
                || type == PacketType.Play.Client.PLAYER_POSITION
                || type == PacketType.Play.Client.PLAYER_FLYING) {
            try {
                handleFlying(event, data);
            } finally {
                // v9.3: the 1.8 client sends a movement every tick, and it is
                // the last packet of the tick: it is its tick end.
                if (data.isLegacyCombatClient()) {
                    data.onLegacyTick();
                } else if (data.isPacketTickClient()) {
                    // 1.9 - 1.21.1: the movement packet is the last of the client's tick (see PlayerData)
                    data.onPacketMove();
                }
                // 0.12: a replay row (the evidence saved on bans)
                data.recordReplayTick();
            }

        } else if (type == PacketType.Play.Client.PLAYER_INPUT) {
            // Since 1.21.2 the client declares the pressed keys. It only arrives when
            // the input changes, so the state must be kept.
            com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerInput input =
                    new com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerInput(event);
            if (!data.isModernClient()) {
                // v9.3: old client through ViaBackwards. The packet
                // is INVENTED by the proxy: the keys are derived from the movement
                // (a backward push becomes "S key", a jump is
                // "jump" only if it rises by exactly 0.42). Only sneak counts,
                // which ViaBackwards takes from the client's real packets.
                // a 1.21.1 client on a 1.21.6+ server sends its shift only through here. The invented
                // packet also comes when only the derived keys change, so only a different shift counts
                if (input.isShift() != data.getContext().packetSneaking) {
                    data.getContext().sneakChanges++;
                }
                data.getContext().packetSneaking = input.isShift();
                data.getContext().inputKnown = false;
                recordInput(data, "via");
                return;
            }
            float forward = (input.isForward() ? 1f : 0f) - (input.isBackward() ? 1f : 0f);
            float sideways = (input.isLeft() ? 1f : 0f) - (input.isRight() ? 1f : 0f);
            data.getContext().inputForward = forward;
            data.getContext().inputSideways = sideways;
            data.getContext().inputKnown = true;
            // Since 1.21.6 sneaking travels here and no longer in the action.
            data.getContext().packetSneaking = input.isShift();
            data.getContext().inputJump = input.isJump();
            try {
                data.getContext().inputSprint = input.isSprint();
            } catch (Throwable oldApi) {
                // field missing in old versions
            }
            data.getInventoryCheck().onInput(forward, sideways, input.isJump());
            data.getAutoArmorCheck().onInput(forward, sideways, input.isJump());
            // 0.12: the sprint key (SprintTap) and the jump key (jump reset)
            data.getSuperKnockbackCheck().onInput(forward, data.getContext().inputSprint);
            data.getJumpResetCheck().onInput(input.isJump());
            recordInput(data, "input");

        } else if (type == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            WrapperPlayClientHeldItemChange wrapper = new WrapperPlayClientHeldItemChange(event);
            data.onHeldItemMaybeChanged();
            data.getAbortBreakingCheck().onSlotChange();
            data.getAutoFishCheck().onSlotChange();
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SLOT_CHANGE, wrapper.getSlot()));
            data.getTickTape().onSlotChange(wrapper.getSlot());
            // after the tape, so the move it may excuse is judged with this slot
            data.getNoSaddleCheck().onSlotChange(wrapper.getSlot());

        } else if (type == PacketType.Play.Client.ENTITY_ACTION) {
            WrapperPlayClientEntityAction wrapper = new WrapperPlayClientEntityAction(event);
            WrapperPlayClientEntityAction.Action action = wrapper.getAction();
            if (action == WrapperPlayClientEntityAction.Action.START_SPRINTING) {
                data.getContext().packetSprinting = true;
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, 1));
            } else if (action == WrapperPlayClientEntityAction.Action.STOP_SPRINTING) {
                data.getContext().packetSprinting = false;
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, 0));
            } else if (action == WrapperPlayClientEntityAction.Action.START_SNEAKING) {
                if (!data.getContext().packetSneaking) {
                    data.getContext().sneakChanges++;
                }
                data.getContext().packetSneaking = true;
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SNEAK_STATE, 1));
                recordInput(data, "action");
            } else if (action == WrapperPlayClientEntityAction.Action.STOP_SNEAKING) {
                if (data.getContext().packetSneaking) {
                    data.getContext().sneakChanges++;
                }
                data.getContext().packetSneaking = false;
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SNEAK_STATE, 0));
                recordInput(data, "action");
            } else if (action == WrapperPlayClientEntityAction.Action.START_FLYING_WITH_ELYTRA) {
                data.onStartGlide();
            }
            // 0.12: the jump value only counts together with the action that carries it.
            data.getBadPacketsCheck().onEntityAction(
                    action == WrapperPlayClientEntityAction.Action.START_JUMPING_WITH_HORSE, wrapper.getJumpBoost());
            if (action == WrapperPlayClientEntityAction.Action.START_JUMPING_WITH_HORSE) {
                // the charge of the horse's next jump
                data.getHorsePhysicsCheck().onRidingJump(wrapper.getJumpBoost());
            }

        } else if (type == PacketType.Play.Client.SPECTATE) {
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPECTATE, 0));

        } else if (type == PacketType.Play.Client.PLAYER_ABILITIES) {
            WrapperPlayClientPlayerAbilities wrapper = new WrapperPlayClientPlayerAbilities(event);
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.ABILITIES_FLIGHT,
                    wrapper.isFlying() ? 1 : 0));

        } else if (type == PacketType.Play.Client.CLICK_WINDOW) {
            data.onHeldItemMaybeChanged();
            // 0.12: menu clicks are sent between one tick and the next, never after an action of the tick
            data.getTickTape().onWindowClick();
            // A click that touches the offhand in the player's inventory
            // (slot 45, or "swap with offhand" = key 40). We
            // note whether at that moment the client was declaring movement
            // keys pressed: with the inventory open vanilla
            // releases them all, so it is a click with the inventory "closed".
            com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow click =
                    new com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow(event);
            boolean offhand = click.getWindowId() == 0 && (click.getSlot() == 45
                    || (click.getWindowClickType()
                    == com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow.WindowClickType.SWAP
                    && click.getButton() == 40));
            if (offhand) {
                dev.prisma.ac.data.MovementContext ctx = data.getContext();
                boolean moving = ctx.inputKnown
                        && (ctx.inputForward != 0f || ctx.inputSideways != 0f || ctx.inputJump);
                data.getAutoTotemCheck().onOffhandClick(moving);
            }
            data.getInventoryCheck().onClick(click.getWindowId(),
                    click.getWindowClickType() == null ? "?" : click.getWindowClickType().name(),
                    click.getSlot());
            // 0.12: autoarmor. The client declares the slots changed by the click: an armor
            // slot (5-8) that gets filled = a piece put on.
            data.getAutoArmorCheck().onWindowClick(click.getWindowId(),
                    click.getWindowId() == 0 ? filledArmorSlot(click) : -1);

        } else if (type == PacketType.Play.Client.CLOSE_WINDOW) {
            try {
                data.getInventoryCheck().onClientClose(
                        new com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientCloseWindow(event)
                                .getWindowId());
            } catch (Throwable unreadable) {
                data.getInventoryCheck().onClientClose();
            }

        } else if (type == PacketType.Play.Client.CLIENT_STATUS) {
            // 0.12: respawn requested by the client (autorespawn)
            try {
                if (new com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClientStatus(event)
                        .getAction() == com.github.retrooper.packetevents.wrapper.play.client
                        .WrapperPlayClientClientStatus.Action.PERFORM_RESPAWN) {
                    data.getAutoRespawnCheck().onRespawnRequest();
                    data.getInventoryCheck().onRespawn();
                }
            } catch (Throwable unreadable) {
                // unreadable action: not judged
            }

        } else if (type == PacketType.Play.Client.PLAYER_LOADED) {
            // the client says its level is loaded. Only noted (replay, /prisma debug): a client
            // that never sends it counts as loaded for the server after 60 ticks, and the checks take the end of the
            // load from its first movement packet
            data.onPlayerLoaded();

        } else if (type == PacketType.Play.Client.CLIENT_TICK_END) {
            // Client tick end: the exact clock for the engine, the
            // timer and the "several things in the same tick" checks.
            //
            // v9.3: ONLY from 1.21.2+ clients. For old clients ViaBackwards
            // invents it with a 50 ms server timer, which is not the client's
            // tick: with jitter there are empty ticks and hits shifted
            // into the wrong tick, and the per-tick checks (triggerbot, backtrack,
            // hitbox) would see things the client never did.
            if (data.isModernClient()) {
                data.onTickEnd();
            }

        } else if (type == PacketType.Play.Client.ANIMATION || isPunch(type)) {
            data.getBreakCheck().onSwing();
            boolean mainHand = true;
            if (type == PacketType.Play.Client.ANIMATION) {
                try {
                    mainHand = new com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientAnimation(event)
                            .getHand() != com.github.retrooper.packetevents.protocol.player.InteractionHand.OFF_HAND;
                } catch (Throwable ignored) {
                    // unreadable hand: the main one
                }
            }
            if (mainHand) {
                data.onSwingPacket();
                // 0.12.1: multiaction C (while digging the client sends a swing every tick)
                data.getMultiActionCheck().onSwing();
                data.getAbortBreakingCheck().onSwing();
            }
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, mainHand ? 0 : 1));
            data.getTickTape().onSwing(mainHand ? dev.prisma.ac.data.TickTape.MAIN_HAND
                    : dev.prisma.ac.data.TickTape.OFF_HAND);

        } else if (type == PacketType.Play.Client.USE_ITEM) {
            data.onUseItemPacket();
            // 0.12.1: multiaction C (using an item while digging)
            data.getMultiActionCheck().onUse(dev.prisma.ac.gui.Lang.t("uso di un oggetto", "using an item"));
            data.onTickAction();
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.USE, 0));
            int useHand = dev.prisma.ac.data.TickTape.MAIN_HAND;
            try {
                if (new com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientUseItem(event).getHand()
                        == com.github.retrooper.packetevents.protocol.player.InteractionHand.OFF_HAND) {
                    useHand = dev.prisma.ac.data.TickTape.OFF_HAND;
                }
            } catch (Throwable ignored) {
                // unreadable hand: the main one
            }
            data.getTickTape().onUseItem(useHand);
            // a trident use starts here (its ticks are counted up to the release)
            data.getExactEngine().onUseItem(useHand == dev.prisma.ac.data.TickTape.OFF_HAND);
            // the pull of the rod after a bite (autofish)
            data.getAutoFishCheck().onUseItem(useHand == dev.prisma.ac.data.TickTape.OFF_HAND, data.getClientTick());
            // 0.12: action sequence number (badpackets)
            try {
                data.getBadPacketsCheck().onSequence(dev.prisma.ac.gui.Lang.t("uso", "use"),
                        new com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientUseItem(event)
                                .getSequence());
            } catch (Throwable ignored) {
                // field missing for this version
            }

        } else if (type == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            // 0.12.1: multiaction C (placing while digging)
            data.getMultiActionCheck().onUse(dev.prisma.ac.gui.Lang.t("piazzamento", "placement"));
            data.onTickAction();
            com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerBlockPlacement place =
                    new com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerBlockPlacement(event);
            com.github.retrooper.packetevents.util.Vector3i pos = place.getBlockPosition();
            com.github.retrooper.packetevents.util.Vector3f cursor = place.getCursorPosition();
            int faceId = place.getFaceId();
            if (faceId < 0 || faceId > 5) {
                // There are 6 faces (0..5): the client does not send a different id.
                data.getBadPacketsCheck().onInvalidFace(faceId);
            } else if (pos != null && cursor != null) {
                // 0.12.1: the client puts the placed block into its world immediately (ClientEdits)
                int[] n = FACE_NORMALS[faceId];
                // 0.12.1: Paper will resend the clicked cell and the adjacent one: they are not block changes
                data.expectResync(pos.getX(), pos.getY(), pos.getZ());
                data.expectResync(pos.getX() + n[0], pos.getY() + n[1], pos.getZ() + n[2]);
                int placeSeq = -1;
                try {
                    placeSeq = place.getSequence();
                } catch (Throwable ignored) {
                    // field missing for this version
                }
                long noteAt = dev.prisma.ac.util.Clock.millis();
                data.getExactEngine().clientEdits().note(dev.prisma.ac.physics.ClientEdits.PLACE, pos.getX() + n[0],
                        pos.getY() + n[1], pos.getZ() + n[2], noteAt, placeSeq);
                // a main-hand click on a door, a trapdoor or a fence gate toggles it in the client's world
                // first (the off hand only gets the click when the main hand does nothing). The engine flips the
                // clicked cell only if it is one the hand opens (CellInfo.toggled)
                boolean mainHand = true;
                try {
                    mainHand = place.getHand() != com.github.retrooper.packetevents.protocol.player.InteractionHand.OFF_HAND;
                } catch (Throwable ignored) {
                    // field missing for this version (1.8: one hand)
                }
                if (mainHand) {
                    data.getExactEngine().clientEdits().note(dev.prisma.ac.physics.ClientEdits.TOGGLE, pos.getX(),
                            pos.getY(), pos.getZ(), noteAt, placeSeq);
                }
                // 0.12: also the "eyes inside the block" flag (1.14+)
                int inside = -1;
                try {
                    java.util.Optional<Boolean> in = place.getInsideBlock();
                    if (in != null && in.isPresent()) {
                        inside = in.get() ? 1 : 0;
                    }
                } catch (Throwable ignored) {
                    // field missing for this version
                }
                data.getScaffoldCheck().onPlacementPacket(faceId, cursor.getX(), cursor.getY(), cursor.getZ(),
                        pos.getX(), pos.getY(), pos.getZ(), inside);
                // 0.12.1: the click in the recording (/prisma record), to study builds outside the server
                dev.prisma.ac.platform.Platform recPlugin = dev.prisma.ac.platform.Platform.get();
                if (recPlugin != null && recPlugin.recorder() != null) {
                    recPlugin.recorder().recordPlace(data, faceId, cursor.getX(), cursor.getY(), cursor.getZ(),
                            pos.getX(), pos.getY(), pos.getZ(), inside);
                }
                data.getBaritoneCheck().onBlockClick(pos.getX(), pos.getY(), pos.getZ(), faceId);
                data.getGodBridgeCheck().onBlockClick(pos.getX(), pos.getY(), pos.getZ(), faceId);
                // 0.12: the click stamp for the packet order within the tick (TickTape)
                int placeHand = dev.prisma.ac.data.TickTape.MAIN_HAND;
                int sequence = -1;
                try {
                    if (place.getHand() == com.github.retrooper.packetevents.protocol.player.InteractionHand.OFF_HAND) {
                        placeHand = dev.prisma.ac.data.TickTape.OFF_HAND;
                    }
                    sequence = place.getSequence();
                } catch (Throwable ignored) {
                    // fields missing for this version
                }
                data.getTickTape().onUseItemOn(pos.getX(), pos.getY(), pos.getZ(), faceId,
                        cursor.getX(), cursor.getY(), cursor.getZ(),
                        inside < 0 ? null : inside == 1, placeHand, sequence);
            }
            // 0.12: action sequence number (badpackets)
            try {
                data.getBadPacketsCheck().onSequence(dev.prisma.ac.gui.Lang.t("piazzamento", "placement"), place.getSequence());
            } catch (Throwable ignored) {
                // field missing for this version
            }
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.USE, 0));

        } else if (type == PacketType.Play.Client.PLAYER_DIGGING) {
            String digAction = "";
            try {
                com.github.retrooper.packetevents.protocol.player.DiggingAction a =
                        new com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging(event)
                                .getAction();
                digAction = a == null ? "" : a.name();
            } catch (Throwable unknownAction) {
                // new action that PacketEvents does not know (the spear hit?)
                digAction = "STAB";
            }
            data.onDigPacket(digAction);
            com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging dig =
                    new com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging(event);
            com.github.retrooper.packetevents.protocol.player.DiggingAction action = dig.getAction();
            com.github.retrooper.packetevents.util.Vector3i digPos = dig.getBlockPosition();
            // 0.12.1: multiaction C (digging in progress: START, then ABORT/STOP; the spear hit as a hit)
            if (action == com.github.retrooper.packetevents.protocol.player.DiggingAction.START_DIGGING) {
                data.getMultiActionCheck().onDigPacket(true);
            } else if (action == com.github.retrooper.packetevents.protocol.player.DiggingAction.CANCELLED_DIGGING
                    || action == com.github.retrooper.packetevents.protocol.player.DiggingAction.FINISHED_DIGGING) {
                data.getMultiActionCheck().onDigPacket(false);
            } else if ("STAB".equals(digAction)) {
                data.getMultiActionCheck().onEntityAttack();
            }
            if (action != null && digPos != null) {
                if (action == com.github.retrooper.packetevents.protocol.player.DiggingAction.START_DIGGING
                        || action == com.github.retrooper.packetevents.protocol.player.DiggingAction.CANCELLED_DIGGING
                        || action == com.github.retrooper.packetevents.protocol.player.DiggingAction.FINISHED_DIGGING) {
                    // 0.12.1: a rejected dig (too far, different block) makes the cell get resent
                    data.expectResync(digPos.getX(), digPos.getY(), digPos.getZ());
                }
                // 0.12.1: the client removes the block from ITS world immediately, the server only when it processes the dig:
                // the exact engine must know it (ClientEdits). A dig start can break on the first hit.
                if (action == com.github.retrooper.packetevents.protocol.player.DiggingAction.FINISHED_DIGGING
                        || action == com.github.retrooper.packetevents.protocol.player.DiggingAction.START_DIGGING) {
                    boolean sure = action == com.github.retrooper.packetevents.protocol.player.DiggingAction.FINISHED_DIGGING
                            || data.getContext().creative;
                    int digSeq = -1;
                    try {
                        digSeq = dig.getSequence();
                    } catch (Throwable ignored) {
                        // field missing for this version
                    }
                    data.getExactEngine().clientEdits().note(sure ? dev.prisma.ac.physics.ClientEdits.BREAK
                                    : dev.prisma.ac.physics.ClientEdits.MAYBE_BREAK, digPos.getX(), digPos.getY(),
                            digPos.getZ(), dev.prisma.ac.util.Clock.millis(), digSeq);
                }
                data.getBreakCheck().onDig(action.name(), digPos.getX(), digPos.getY(), digPos.getZ());
                // 0.12.1: abortbreaking (START / ABORT / STOP of the open dig; the hand swap changes the item)
                if (action == com.github.retrooper.packetevents.protocol.player.DiggingAction.SWAP_ITEM_WITH_OFFHAND) {
                    data.getAbortBreakingCheck().onSlotChange();
                    data.getAutoFishCheck().onSlotChange();
                    // the trident of a use may change hand
                    data.getExactEngine().onHeldItemMaybeChanged();
                } else {
                    data.getAbortBreakingCheck().onDig(action.name(), digPos.getX(), digPos.getY(), digPos.getZ());
                }
                if (action == com.github.retrooper.packetevents.protocol.player.DiggingAction.START_DIGGING
                        || action == com.github.retrooper.packetevents.protocol.player.DiggingAction.FINISHED_DIGGING) {
                    // 0.12.1: also whether it is a click (START) and where it started from (see NukerCheck.recentClicks)
                    data.getNukerCheck().onDigPacket(digPos.getX(), digPos.getY(), digPos.getZ(), dig.getBlockFaceId(),
                            action == com.github.retrooper.packetevents.protocol.player.DiggingAction.START_DIGGING,
                            data.getPacketPosition());
                }
                if (action == com.github.retrooper.packetevents.protocol.player.DiggingAction.START_DIGGING) {
                    data.getBaritoneCheck().onDigStart(digPos.getX(), digPos.getY(), digPos.getZ(),
                            dig.getBlockFaceId());
                }
                // 0.12: item actions (drop, release, hand swap):
                // the vanilla client sends them with block 0,0,0 and face 0.
                if (action == com.github.retrooper.packetevents.protocol.player.DiggingAction.DROP_ITEM
                        || action == com.github.retrooper.packetevents.protocol.player.DiggingAction.DROP_ITEM_STACK
                        || action == com.github.retrooper.packetevents.protocol.player.DiggingAction.RELEASE_USE_ITEM
                        || action == com.github.retrooper.packetevents.protocol.player.DiggingAction.SWAP_ITEM_WITH_OFFHAND) {
                    data.getBadPacketsCheck().onItemAction(action.name(), digPos.getX(), digPos.getY(), digPos.getZ(),
                            dig.getBlockFaceId());
                }
                // 0.12: dig start and dig end use the action counter
                // (the abort does not: it always sends 0)
                if (action == com.github.retrooper.packetevents.protocol.player.DiggingAction.START_DIGGING
                        || action == com.github.retrooper.packetevents.protocol.player.DiggingAction.FINISHED_DIGGING) {
                    data.getBadPacketsCheck().onSequence(dev.prisma.ac.gui.Lang.t("scavo", "digging"), dig.getSequence());
                }
            }
            data.getTickTape().onDig(
                    action == com.github.retrooper.packetevents.protocol.player.DiggingAction.START_DIGGING
                            ? dev.prisma.ac.data.TickTape.DIG_START
                            : action == com.github.retrooper.packetevents.protocol.player.DiggingAction.SWAP_ITEM_WITH_OFFHAND
                            || action == com.github.retrooper.packetevents.protocol.player.DiggingAction.DROP_ITEM
                            || action == com.github.retrooper.packetevents.protocol.player.DiggingAction.DROP_ITEM_STACK
                            ? dev.prisma.ac.data.TickTape.DIG_ITEM : dev.prisma.ac.data.TickTape.DIG_OTHER);
            if (action == com.github.retrooper.packetevents.protocol.player.DiggingAction.RELEASE_USE_ITEM) {
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.RELEASE_USE, 0));
            } else if (action == com.github.retrooper.packetevents.protocol.player.DiggingAction.DROP_ITEM
                    || action == com.github.retrooper.packetevents.protocol.player.DiggingAction.DROP_ITEM_STACK) {
                // 0.12.1: the swing that follows is not a click (autoclicker)
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.DROP, 0));
            } else if (action == com.github.retrooper.packetevents.protocol.player.DiggingAction.START_DIGGING) {
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.DIG_START, 0));
            } else if (action == com.github.retrooper.packetevents.protocol.player.DiggingAction.CANCELLED_DIGGING
                    || action == com.github.retrooper.packetevents.protocol.player.DiggingAction.FINISHED_DIGGING) {
                // a broken block (1) starts the client's destroyDelay, a cancelled digging (0) does not
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.DIG_END,
                        action == com.github.retrooper.packetevents.protocol.player.DiggingAction.FINISHED_DIGGING
                                ? 1 : 0));
            }

        } else if (type == PacketType.Play.Client.INTERACT_ENTITY) {
            WrapperPlayClientInteractEntity wrapper = new WrapperPlayClientInteractEntity(event);
            if (wrapper.getAction() == WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
                onAttack(event, data, uuid, wrapper.getEntityId());
                return;
            }
            // 0.12: the aurabot test bot exists only in the client of this player (see onAttack): a right click
            // on it does not reach the server either
            dev.prisma.ac.check.combat.AuraBotCheck.Bot bot = testBot(uuid);
            if (bot != null && bot.entityId() == wrapper.getEntityId()) {
                event.setCancelled(true);
                return;
            }
            // 0.12.1: multiaction C (right-click on an entity while digging)
            data.getMultiActionCheck().onUse(dev.prisma.ac.gui.Lang.t("click destro su un'entita'", "right-clicking an entity"));
            // Right-click on an entity: it is a "use", like the item in the air.
            data.onTickAction();
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.USE, 0));
            data.getTickTape().onInteract(false, wrapper.getEntityId());

        } else if (isAttack(type)) {
            // 0.12.1 (26.1+): the hit has its own packet. Before this, every hit of a 26.x client went unseen: no
            // combat window (the aim checks judge only in combat), and reach, killaura, hitbox... blind
            int entityId = attackEntityId(event);
            if (entityId != Integer.MIN_VALUE) {
                if (data.markAttackPacketSeen()) {
                    dev.prisma.ac.platform.Platform plugin = dev.prisma.ac.platform.Platform.get();
                    if (plugin != null) {
                        plugin.logger().info(data.getName() + dev.prisma.ac.gui.Lang.t(
                                ": i colpi arrivano come pacchetto ATTACK (client 26.x), letti dai check",
                                ": hits arrive as ATTACK packets (26.x client), read by the checks"));
                    }
                }
                onAttack(event, data, uuid, entityId);
            }
        }
    }

    /** A hit on an entity: INTERACT_ENTITY ATTACK up to 1.21.11, the ATTACK packet from 26.1. */
    private static void onAttack(PacketReceiveEvent event, PlayerData data, UUID uuid, int entityId) {
        // 0.12: the aurabot test bot exists only in the client of this
        // player. The hit does not reach the server (it does not know it) and does not
        // go through the other checks (for them it never existed): it is
        // judged only by aurabot.
        dev.prisma.ac.check.combat.AuraBotCheck.Bot bot = testBot(uuid);
        if (bot != null && bot.entityId() == entityId) {
            event.setCancelled(true);
            data.getAuraBotCheck().onBotAttack(bot);
            bot.onHit(event.getUser(), dev.prisma.ac.util.Clock.millis());
            return;
        }
        // the lure test's decoy, likewise only in this client, beyond reach: judged only by the lure check
        if (entityId == data.getLureCheck().getLureId()) {
            event.setCancelled(true);
            data.getLureCheck().onLureHit();
            return;
        }
        // 0.12.1: multiaction C: the hit also does the swing, which from here on no longer proves digging
        data.getMultiActionCheck().onEntityAttack();
        // 0.12.1: abortbreaking B (vanilla sends ABORT in the same tick)
        data.getAbortBreakingCheck().onEntityAttack();
        // v9.3: positions sent BEFORE the hit in the same tick
        // (packet criticals, mace with the fake fall). The
        // vanilla client never does this: the hit is cancelled before
        // the server processes it.
        if (data.getCriticalsCheck().onAttackPacket(entityId)) {
            event.setCancelled(true);
        }
        // 0.12: impossible hit on a crystal (guessed id, place
        // and break in the same tick): cancelled, the crystal does not explode.
        // Before the tape, which still has to count this hit.
        if (data.getAutoCrystalCheck().onAttackPacket(entityId)) {
            event.setCancelled(true);
        }
        // 0.12.1: vehicleonehit: a burst of hits on a boat or minecart in one tick. The hits beyond
        // the first of the tick are cancelled here, before the server adds their damage.
        if (data.getVehicleOneHitCheck().onAttackPacket(entityId)) {
            event.setCancelled(true);
        }
        data.getTickTape().onInteract(true, entityId);
        data.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, entityId));
        // The combat window is ALWAYS updated, even when
        // we cancel the hit. Otherwise the mitigation sabotages
        // itself: it cancels the attacks, the window expires, the checks that
        // depend on combat turn off and the cheater is back
        // clean right while we were stopping him.
        data.handleAttack(entityId);

        if (data.areAttacksBlocked()) {
            event.setCancelled(true);
        }
    }

    /**
     * 0.12.1 (26.1+): ServerboundAttackPacket (PacketEvents 2.14: ATTACK), only the entity id. Recognized by name
     * like PUNCH: the plugin is compiled against PacketEvents 2.12.1, which does not have it.
     */
    /** A key change in the recording (/prisma record), to study sneak timing while bridging outside the server. */
    private static void recordInput(PlayerData data, String source) {
        dev.prisma.ac.platform.Platform plugin = dev.prisma.ac.platform.Platform.get();
        if (plugin != null && plugin.recorder() != null) {
            plugin.recorder().recordInput(data, source);
        }
    }

    /** The aurabot test bot shown to this player, if any. */
    private static dev.prisma.ac.check.combat.AuraBotCheck.Bot testBot(UUID uuid) {
        dev.prisma.ac.platform.Platform plugin = dev.prisma.ac.platform.Platform.get();
        return plugin == null ? null : plugin.testBot(uuid);
    }

    private static boolean isAttack(PacketTypeCommon type) {
        return type != null && "ATTACK".equals(type.getName());
    }

    private static volatile java.lang.reflect.Method attackGetEntityId;
    private static volatile java.lang.reflect.Constructor<?> attackWrapper;
    private static volatile boolean attackUnreadable;

    /**
     * The entity id of an ATTACK packet, read with PacketEvents' own wrapper (WrapperPlayClientAttack, PacketEvents
     * 2.14+, which every 26.x server has). Integer.MIN_VALUE if it cannot be read (logged once).
     */
    private static int attackEntityId(PacketReceiveEvent event) {
        if (attackUnreadable) {
            return Integer.MIN_VALUE;
        }
        try {
            if (attackWrapper == null) {
                Class<?> wrapper = Class.forName(
                        "com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientAttack");
                attackGetEntityId = wrapper.getMethod("getEntityId");
                attackWrapper = wrapper.getConstructor(PacketReceiveEvent.class);
            }
            return (Integer) attackGetEntityId.invoke(attackWrapper.newInstance(event));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException error) {
            attackUnreadable = true;
            dev.prisma.ac.platform.Platform plugin = dev.prisma.ac.platform.Platform.get();
            if (plugin != null) {
                plugin.logger().warning(dev.prisma.ac.gui.Lang.t(
                        "Pacchetto ATTACK (client 26.x) illeggibile con questa PacketEvents (serve la 2.14+): i colpi dei client 26.x non si vedono. ",
                        "ATTACK packet (26.x clients) unreadable with this PacketEvents (2.14+ needed): hits of 26.x clients are not seen. ")
                        + error);
            }
            return Integer.MIN_VALUE;
        }
    }

    /**
     * 0.12 (autoarmor): the armor slot (5-8) that the click fills
     * according to the client, -1 if none. Since 1.21.5 the changed slots
     * arrive "hashed" (empty = empty Optional); before that, as items.
     */
    private static int filledArmorSlot(
            com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow click) {
        try {
            java.util.Map<Integer, java.util.Optional<com.github.retrooper.packetevents.protocol.item.HashedStack>>
                    hashed = click.getHashedSlots();
            if (hashed != null && !hashed.isEmpty()) {
                for (java.util.Map.Entry<Integer, java.util.Optional<
                        com.github.retrooper.packetevents.protocol.item.HashedStack>> e : hashed.entrySet()) {
                    int slot = e.getKey();
                    if (slot >= 5 && slot <= 8 && e.getValue() != null && e.getValue().isPresent()) {
                        return slot;
                    }
                }
                return -1;
            }
        } catch (Throwable older) {
            // old format: below
        }
        try {
            java.util.Optional<java.util.Map<Integer, com.github.retrooper.packetevents.protocol.item.ItemStack>> slots =
                    click.getSlots();
            if (slots != null && slots.isPresent()) {
                for (java.util.Map.Entry<Integer, com.github.retrooper.packetevents.protocol.item.ItemStack> e
                        : slots.get().entrySet()) {
                    int slot = e.getKey();
                    if (slot >= 5 && slot <= 8 && e.getValue() != null && !e.getValue().isEmpty()) {
                        return slot;
                    }
                }
            }
        } catch (Throwable ignored) {
            // unreadable slots: no piece
        }
        return -1;
    }

    // ---- v9.3: real client version ----
    private static volatile boolean viaChecked;
    private static volatile java.lang.reflect.Method viaGetApi;
    private static volatile java.lang.reflect.Method viaPlayerVersion;

    /**
     * 0.12.1 (26.3): the attack key's swing travels as ServerboundPunchPacket (PacketEvents 2.14: PUNCH), no longer as
     * an arm animation: clicks, hits, misses and every tick of digging (Minecraft.startAttack and continueAttack). It is
     * the main hand's swing of before; the animation packet stays only for item use. Recognized by name: the plugin is
     * compiled against PacketEvents 2.12.1, which does not have it.
     */
    private static boolean isPunch(PacketTypeCommon type) {
        return type != null && "PUNCH".equals(type.getName());
    }

    /**
     * With ViaVersion on the server, the version is asked first from Via (the only
     * one that knows it for sure), then from PacketEvents. If the client is older
     * than 1.21.2 it is written once to the log: the "tick end" and "keys" packets
     * that Via invents for it are ignored.
     */
    private static void resolveClientVersion(PacketReceiveEvent event, PlayerData data, UUID uuid) {
        int protocol = -1;
        if (!viaChecked) {
            try {
                Class<?> via = Class.forName("com.viaversion.viaversion.api.Via");
                Class<?> api = Class.forName("com.viaversion.viaversion.api.ViaAPI");
                viaGetApi = via.getMethod("getAPI");
                viaPlayerVersion = api.getMethod("getPlayerVersion", UUID.class);
            } catch (Throwable absent) {
                viaGetApi = null;
            }
            viaChecked = true;
        }
        if (viaGetApi != null) {
            try {
                Object value = viaPlayerVersion.invoke(viaGetApi.invoke(null), uuid);
                if (value instanceof Integer) {
                    protocol = (Integer) value;
                }
            } catch (Throwable ignored) {
                protocol = -1;
            }
        }
        if (protocol <= 0) {
            try {
                com.github.retrooper.packetevents.protocol.player.ClientVersion version =
                        event.getUser().getClientVersion();
                if (version != null && version.getProtocolVersion() > 0) {
                    protocol = version.getProtocolVersion();
                }
            } catch (Throwable ignored) {
                // unreadable version: stays "modern"
            }
        }
        if (protocol <= 0) {
            return;
        }
        data.setClientProtocol(protocol);
        if (!data.isModernClient()) {
            dev.prisma.ac.platform.Platform plugin = dev.prisma.ac.platform.Platform.get();
            if (plugin != null) {
                plugin.logger().info(data.getName() + dev.prisma.ac.gui.Lang.t(" entra con un client vecchio (protocollo ", " joins with an old client (protocol ") + protocol
                        + (data.isLegacyCombatClient() ? ", 1.8" : "")
                        + dev.prisma.ac.gui.Lang.t("): fine del tick e tasti di ViaVersion ignorati.", "): ViaVersion's tick end and inputs ignored."));
            }
        }
    }

    /** The four movement/rotation packets (Netty thread). */
    private void handleFlying(PacketReceiveEvent event, PlayerData data) {
        WrapperPlayClientPlayerFlying wrapper = new WrapperPlayClientPlayerFlying(event);
        // the first movement packet after a confirmation of ours is the PosRot reply. Taken before the
        // duplicate check: a reply at the same position is not counted, and the next packet is the tick's own.
        boolean teleportReply = data.takeTeleportReply();
        data.setOnGround(wrapper.isOnGround());
        // 0.12: after a teleport confirmation, the rotation of the reply (NoRotate)
        data.getBadPacketsCheck().onFlying(wrapper.hasRotationChanged(),
                wrapper.getLocation().getYaw(), wrapper.getLocation().getPitch());

        // The DUPLICATE: since 1.17 the client, when it uses an item in the air
        // (pearl, potion, food, bow...), sends one extra position before
        // the use packet. It is not a tick.
        //
        // v4: before, it was only recognized if the ROTATION was also identical
        // to the last one. But the client puts the CURRENT rotation in it: if the
        // mouse had moved (always, in PvP) the duplicate passed for a
        // real tick, and the engine saw a tick stopped in mid-air: "0.3
        // blocks of flight" on every pearl thrown while jumping. Now an identical
        // POSITION is enough: a vanilla client never resends the same
        // position as movement (if it does not move it only sends the
        // rotation), so nothing is lost. The rotation, if present,
        // is processed anyway.
        boolean duplicate = false;
        boolean samePosition = false;
        if (wrapper.hasPositionChanged()) {
            com.github.retrooper.packetevents.util.Vector3d pos = wrapper.getLocation().getPosition();
            samePosition = data.isSamePacketPosition(pos.getX(), pos.getY(), pos.getZ());
            if (wrapper.hasRotationChanged()) {
                duplicate = data.isDuplicateMove(pos.getX(), pos.getY(), pos.getZ(),
                        wrapper.getLocation().getYaw(), wrapper.getLocation().getPitch());
            }
        }
        data.handleTickPacket(duplicate || (samePosition && wrapper.hasRotationChanged()));
        data.noteFlyingKind(duplicate, samePosition && wrapper.hasRotationChanged());
        if (duplicate) {
            return;
        }
        if (!samePosition) {
            data.countMovePacket(teleportReply);
        }
        data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
        data.getTickTape().onMove(!wrapper.hasPositionChanged() && wrapper.hasRotationChanged());

        // The view of THIS tick goes into the context before the engine: it is the
        // view with which the client applied keys, jump and gliding.
        if (wrapper.hasRotationChanged()) {
            float packetYaw = wrapper.getLocation().getYaw();
            float packetPitch = wrapper.getLocation().getPitch();
            if (Float.isFinite(packetYaw) && Float.isFinite(packetPitch)) {
                data.getContext().yaw = packetYaw;
                data.getContext().pitch = packetPitch;
                data.getContext().yawKnown = true;
            }
        }

        if (wrapper.hasPositionChanged() && !samePosition) {
            com.github.retrooper.packetevents.util.Vector3d position =
                    wrapper.getLocation().getPosition();
            if (!Double.isFinite(position.getX()) || !Double.isFinite(position.getY())
                    || !Double.isFinite(position.getZ())) {
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.NOT_A_NUMBER, 0));
                return;
            }
            data.rememberPacketPosition(position.getX(), position.getY(), position.getZ());
            boolean collision = false;
            try {
                collision = wrapper.isHorizontalCollision();
            } catch (Throwable oldApi) {
                // old PacketEvents: no flag
            }
            data.handleMovement(position.getY(), position.getX(), position.getZ(),
                    wrapper.isOnGround(), collision);
        }

        if (!wrapper.hasRotationChanged()) {
            return;
        }

        float yaw = wrapper.getLocation().getYaw();
        float pitch = wrapper.getLocation().getPitch();
        data.rememberPacketRotation(yaw, pitch);

        // Pitch beyond 90 degrees is NOT discarded: it is impossible for a
        // vanilla client, so it must reach AimInvalidCheck.
        //
        // Non-numeric values, on the other hand, we discard, but first we FLAG them:
        // they used to be thrown away silently, so a client that
        // sent them passed without leaving a trace.
        if (Float.isNaN(yaw) || Float.isNaN(pitch)
                || Float.isInfinite(yaw) || Float.isInfinite(pitch)) {
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.NOT_A_NUMBER, 0));
            return;
        }

        data.handleRotation(new Vec2f(yaw, pitch));

    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        UUID uuid = event.getUser() == null ? null : event.getUser().getUUID();
        if (uuid == null) {
            return;
        }
        // Our transactions: the order number is assigned HERE, when the
        // PING actually goes out to the client. It is the order in which the client
        // will process it, whatever thread created it.
        // 0.12.1: the server confirms the blocks predicted by the client (digs, placements) up to a sequence: the
        // client applies it before replying to the PING sent afterwards (ClientEdits)
        if (event.getPacketType() == PacketType.Play.Server.ACKNOWLEDGE_BLOCK_CHANGES) {
            PlayerData data = dataManager.get(uuid);
            if (data != null) {
                try {
                    int sequence = new com.github.retrooper.packetevents.wrapper.play.server
                            .WrapperPlayServerAcknowledgeBlockChanges(event).getSequence();
                    data.getExactEngine().clientEdits().serverAck(sequence, data.getTransactions().lastSentSeq() + 1);
                } catch (Throwable ignored) {
                    // unreadable packet: the edits expire by time
                }
            }
            return;
        }
        if (event.getPacketType() == PacketType.Play.Server.PING) {
            PlayerData data = dataManager.get(uuid);
            if (data != null) {
                com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPing ping =
                        new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPing(event);
                data.getTransactions().onPingSent(ping.getId());
                data.getBacktrackCheck().onPingSent(dev.prisma.ac.util.Clock.nanos());
                // 0.12.1 (fakelag): the instant the PING actually goes out (the "after send" tasks run once the flush is done)
                final int pingId = ping.getId();
                final dev.prisma.ac.data.TransactionTracker tracker = data.getTransactions();
                event.getTasksAfterSend().add(() -> tracker.onPingOnWire(pingId, dev.prisma.ac.util.Clock.nanos()));
            }
            return;
        }

        // Explosions, wind charges, crystals: the push travels INSIDE the
        // explosion packet, not as ENTITY_VELOCITY, and the client
        // ADDS it to its velocity. Before, it was invisible: every wind charge in
        // PvP was a potential speed and fly false positive.
        if (event.getPacketType() == PacketType.Play.Server.EXPLOSION) {
            PlayerData data = dataManager.get(uuid);
            if (data == null) {
                return;
            }
            com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerExplosion explosion =
                    new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerExplosion(event);
            com.github.retrooper.packetevents.util.Vector3d knockback = explosion.getKnockback();
            if (knockback != null && (knockback.getX() != 0.0 || knockback.getY() != 0.0 || knockback.getZ() != 0.0)) {
                final double ex = knockback.getX();
                final double ey = knockback.getY();
                final double ez = knockback.getZ();
                // Recorded AFTER the actual send (if another plugin cancels the
                // packet, the task does not run), then a PING right behind it.
                event.getTasksAfterSend().add(() -> {
                    data.handleServerExplosion(ex, ey, ez);
                    data.getTransactions().send();
                });
            }
            return;
        }

        // Block changes sent to the client: the client will see them in half a
        // ping. Until then it can legitimately click a block that on the
        // server is no longer there (airplace) or not see a wall just placed.
        if (event.getPacketType() == PacketType.Play.Server.BLOCK_CHANGE) {
            PlayerData data = dataManager.get(uuid);
            if (data != null) {
                com.github.retrooper.packetevents.util.Vector3i pos =
                        new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange(event)
                                .getBlockPosition();
                // 0.12.1: resending a cell for a player's packet is not a change (see expectResync)
                if (pos != null && !data.consumeResync(pos.getX(), pos.getY(), pos.getZ())) {
                    data.markBlockChange(pos.getX(), pos.getY(), pos.getZ());
                }
            }
            return;
        }
        if (event.getPacketType() == PacketType.Play.Server.MULTI_BLOCK_CHANGE) {
            PlayerData data = dataManager.get(uuid);
            if (data != null) {
                com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerMultiBlockChange.EncodedBlock[] blocks =
                        new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerMultiBlockChange(event)
                                .getBlocks();
                if (blocks != null) {
                    for (com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerMultiBlockChange.EncodedBlock b : blocks) {
                        data.markBlockChange(b.getX(), b.getY(), b.getZ());
                    }
                }
            }
            return;
        }

        // Containers opened and closed by the server (inventory check). Behind
        // the opening a marked PING goes out: its PONG tells when the client
        // actually saw the container.
        if (event.getPacketType() == PacketType.Play.Server.OPEN_WINDOW) {
            PlayerData data = dataManager.get(uuid);
            if (data != null) {
                final int windowId = new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerOpenWindow(event)
                        .getContainerId();
                event.getTasksAfterSend().add(() -> {
                    int marker = data.getTransactions().sendMarker();
                    data.getInventoryCheck().onServerOpen(windowId, marker);
                });
            }
            return;
        }
        // 0.12: the horse window also has its own packet (its own id)
        if (event.getPacketType() == PacketType.Play.Server.OPEN_HORSE_WINDOW) {
            PlayerData data = dataManager.get(uuid);
            if (data != null) {
                final int windowId = new com.github.retrooper.packetevents.wrapper.play.server
                        .WrapperPlayServerOpenHorseWindow(event).getWindowId();
                event.getTasksAfterSend().add(() -> {
                    int marker = data.getTransactions().sendMarker();
                    data.getInventoryCheck().onServerOpen(windowId, marker);
                });
            }
            return;
        }
        if (event.getPacketType() == PacketType.Play.Server.CLOSE_WINDOW) {
            PlayerData data = dataManager.get(uuid);
            if (data != null) {
                try {
                    data.getInventoryCheck().onServerClose(
                            new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerCloseWindow(event)
                                    .getWindowId());
                } catch (Throwable unreadable) {
                    data.getInventoryCheck().onServerClose();
                }
            }
            return;
        }

        // v9: player positions sent to this client, with the
        // transaction right before (hitbox check: what the client was seeing).
        PacketTypeCommon sendType = event.getPacketType();
        if (sendType == PacketType.Play.Server.SPAWN_ENTITY || sendType == PacketType.Play.Server.SPAWN_PLAYER
                || sendType == PacketType.Play.Server.ENTITY_RELATIVE_MOVE
                || sendType == PacketType.Play.Server.ENTITY_RELATIVE_MOVE_AND_ROTATION
                || sendType == PacketType.Play.Server.ENTITY_TELEPORT
                || sendType == PacketType.Play.Server.ENTITY_POSITION_SYNC
                || sendType == PacketType.Play.Server.DESTROY_ENTITIES) {
            PlayerData data = dataManager.get(uuid);
            if (data != null) {
                try {
                    trackEntityPacket(event, sendType, data);
                } catch (Throwable ignored) {
                    // unexpected format: the hitbox check skips that target
                }
            }
        }

        // v8: death or world change. The client creates a new player without sending the "stops". Without
        // resetting here the first "start sprint" after the respawn looked repeated. The packet sprint
        // state survives RESPAWN (the new player inherits "was sprinting"), JOIN_GAME starts from zero.
        if (event.getPacketType() == PacketType.Play.Server.RESPAWN
                || event.getPacketType() == PacketType.Play.Server.JOIN_GAME) {
            PlayerData data = dataManager.get(uuid);
            if (data != null) {
                data.onRespawnPacket(event.getPacketType() == PacketType.Play.Server.JOIN_GAME);
                data.clearTracked();
                // The client drops all the entities and receives them again.
                data.getEntityView().clear();
                data.getTickTape().onRespawn();
                data.getAutoCrystalCheck().onRespawn();
                data.getVehicleOneHitCheck().onRespawn();
                if (event.getPacketType() == PacketType.Play.Server.JOIN_GAME) {
                    // 0.12.1: after a reconfiguration the client starts from scratch: the view is complete
                    data.getSeenEntities().onJoinGame();
                }
            }
            return;
        }

        // 0.12: states that the SERVER changes and that badpackets compares with the
        // client. They are noted when the packet goes out: from then on the client can
        // already use them, before the main thread sample (every 2 ticks).
        if (event.getPacketType() == PacketType.Play.Server.HELD_ITEM_CHANGE) {
            // the slot is changed by the server: the client applies it and sends it back
            PlayerData data = dataManager.get(uuid);
            if (data != null) {
                data.getBadPacketsCheck().onServerSlot();
                // the item of a trident use may change
                data.getExactEngine().onHeldItemMaybeChanged();
                try {
                    data.getTickTape().onServerSlot(new com.github.retrooper.packetevents.wrapper.play.server
                            .WrapperPlayServerHeldItemChange(event).getSlot());
                } catch (Throwable ignored) {
                    // unexpected format: the slot stays the previous one
                }
            }
            return;
        }
        if (event.getPacketType() == PacketType.Play.Server.PLAYER_ABILITIES) {
            PlayerData data = dataManager.get(uuid);
            if (data != null) {
                com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerAbilities abilities =
                        new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerAbilities(event);
                if (abilities.isFlightAllowed() || abilities.isFlying()) {
                    data.markCouldFly(dev.prisma.ac.util.Clock.millis());
                }
            }
            return;
        }
        if (event.getPacketType() == PacketType.Play.Server.CHANGE_GAME_STATE) {
            PlayerData data = dataManager.get(uuid);
            if (data != null) {
                com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChangeGameState state =
                        new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChangeGameState(event);
                if (state.getReason()
                        == com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChangeGameState.Reason.CHANGE_GAME_MODE
                        && Math.round(state.getValue()) == 3) {
                    data.markSpectator(dev.prisma.ac.util.Clock.millis());
                }
            }
            return;
        }

        // The server moves/corrects the boat: the ticks right after are not physics.
        if (event.getPacketType() == PacketType.Play.Server.VEHICLE_MOVE) {
            PlayerData data = dataManager.get(uuid);
            if (data != null) {
                data.getContext().vehicleCorrectedAt = dev.prisma.ac.util.Clock.millis();
            }
            return;
        }

        // The server teleported the player: the next rotation
        // may be an artificial jump. We pause the checks.
        if (event.getPacketType() == PacketType.Play.Server.PLAYER_ROTATION) {
            // v10 (1.21.2+): the server turns the view (/rotate, plugins) without
            // moving: the rotation jump is not from the mouse
            PlayerData data = dataManager.get(uuid);
            if (data != null) {
                data.setLastTeleport(dev.prisma.ac.util.Clock.millis());
                // 0.12: the client's reply arrives before its tick, it is not "post"
                data.getTickTape().onServerRotation();
            }
        } else if (event.getPacketType() == PacketType.Play.Server.PLAYER_POSITION_AND_LOOK) {
            PlayerData data = dataManager.get(uuid);
            if (data != null) {
                // 0.12.1: the pause is decided by PlayerData (until confirmation for short teleports, by time
                // for long ones and for clients that do not confirm): before, it was always at least 1 s from the send
                try {
                    com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerPositionAndLook tp =
                            new com.github.retrooper.packetevents.wrapper.play.server
                                    .WrapperPlayServerPlayerPositionAndLook(event);
                    data.onTeleportSent(tp.getTeleportId(), tp.getX(), tp.getY(), tp.getZ(),
                            tp.isRelativeFlag(com.github.retrooper.packetevents.protocol.teleport.RelativeFlag.X),
                            tp.isRelativeFlag(com.github.retrooper.packetevents.protocol.teleport.RelativeFlag.Y),
                            tp.isRelativeFlag(com.github.retrooper.packetevents.protocol.teleport.RelativeFlag.Z),
                            tp.getYaw(), tp.getPitch(),
                            tp.isRelativeFlag(com.github.retrooper.packetevents.protocol.teleport.RelativeFlag.YAW),
                            tp.isRelativeFlag(com.github.retrooper.packetevents.protocol.teleport.RelativeFlag.PITCH));
                } catch (Throwable ignored) {
                    // different format: only the time window remains
                    data.setLastTeleport(dev.prisma.ac.util.Clock.millis());
                }
            }

        } else if (event.getPacketType() == PacketType.Play.Server.ENTITY_VELOCITY) {
            PlayerData data = dataManager.get(uuid);
            if (data == null) {
                return;
            }
            com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityVelocity wrapper =
                    new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityVelocity(event);
            // A push to HIS boat (explosion, hit, bubble): boat fly
            // must stay still for a moment.
            if (wrapper.getEntityId() == data.getContext().vehicleId) {
                data.getContext().vehiclePushedAt = dev.prisma.ac.util.Clock.millis();
                return;
            }
            // We only care about pushes aimed at HIM, not those of others.
            if (wrapper.getEntityId() != data.getEntityId()) {
                return;
            }
            com.github.retrooper.packetevents.util.Vector3d velocity = wrapper.getVelocity();
            final double vx = velocity.getX();
            final double vy = velocity.getY();
            final double vz = velocity.getZ();
            // The push is recorded only when the packet has actually GONE OUT:
            // knockback plugins often cancel the vanilla one and
            // send their own. Recording it here, at the event, meant
            // expecting a push the client would never have received.
            // Right after, a PING: its PONG tells the exact tick of arrival.
            event.getTasksAfterSend().add(() -> {
                data.handleServerVelocity(vx, vy, vz);
                data.getTransactions().send();
            });
        }
    }

    private static void trackEntityPacket(PacketSendEvent event, PacketTypeCommon type, PlayerData data) {
        if (type == PacketType.Play.Server.SPAWN_ENTITY) {
            com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity w =
                    new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity(event);
            com.github.retrooper.packetevents.util.Vector3d p = w.getPosition();
            if (w.getEntityType() == com.github.retrooper.packetevents.protocol.entity.type.EntityTypes.PLAYER) {
                data.onTrackedSpawn(w.getEntityId(), p.getX(), p.getY(), p.getZ());
            } else if (EntityTrackListener.isLiving(w.getEntityType())) {
                // 0.12: mobs too (hitbox against mobs). 0.12.1: at any distance
                // (before, only within 32 blocks: those that arrived from far away were never judged)
                data.onTrackedSpawn(w.getEntityId(), p.getX(), p.getY(), p.getZ());
            }
        } else if (type == PacketType.Play.Server.SPAWN_PLAYER) {
            com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnPlayer w =
                    new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnPlayer(event);
            com.github.retrooper.packetevents.util.Vector3d p = w.getPosition();
            data.onTrackedSpawn(w.getEntityId(), p.getX(), p.getY(), p.getZ());
        } else if (type == PacketType.Play.Server.ENTITY_RELATIVE_MOVE) {
            com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMove w =
                    new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMove(event);
            data.onTrackedMove(w.getEntityId(), w.getDeltaX(), w.getDeltaY(), w.getDeltaZ(), true, true, true);
        } else if (type == PacketType.Play.Server.ENTITY_RELATIVE_MOVE_AND_ROTATION) {
            com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMoveAndRotation w =
                    new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMoveAndRotation(event);
            data.onTrackedMove(w.getEntityId(), w.getDeltaX(), w.getDeltaY(), w.getDeltaZ(), true, true, true);
        } else if (type == PacketType.Play.Server.ENTITY_TELEPORT) {
            com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport w =
                    new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport(event);
            com.github.retrooper.packetevents.util.Vector3d p = w.getPosition();
            boolean rx = false;
            boolean ry = false;
            boolean rz = false;
            try {
                com.github.retrooper.packetevents.protocol.teleport.RelativeFlag f = w.getRelativeFlags();
                if (f != null) {
                    rx = f.has(com.github.retrooper.packetevents.protocol.teleport.RelativeFlag.X);
                    ry = f.has(com.github.retrooper.packetevents.protocol.teleport.RelativeFlag.Y);
                    rz = f.has(com.github.retrooper.packetevents.protocol.teleport.RelativeFlag.Z);
                }
            } catch (Throwable older) {
                // versions without the flag: absolute
            }
            data.onTrackedMove(w.getEntityId(), p.getX(), p.getY(), p.getZ(), rx, ry, rz);
        } else if (type == PacketType.Play.Server.ENTITY_POSITION_SYNC) {
            com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityPositionSync w =
                    new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityPositionSync(event);
            com.github.retrooper.packetevents.util.Vector3d p = w.getValues().getPosition();
            data.onTrackedMove(w.getId(), p.getX(), p.getY(), p.getZ(), false, false, false);
        } else if (type == PacketType.Play.Server.DESTROY_ENTITIES) {
            com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities w =
                    new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities(event);
            for (int id : w.getEntityIds()) {
                data.onTrackedRemove(id);
            }
        }
    }
}
