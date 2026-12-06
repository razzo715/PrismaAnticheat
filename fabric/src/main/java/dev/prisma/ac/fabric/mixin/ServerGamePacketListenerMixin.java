package dev.prisma.ac.fabric.mixin;

import dev.prisma.ac.fabric.FabricEvents;
import net.minecraft.network.protocol.game.ServerboundChatCommandPacket;
import net.minecraft.network.protocol.game.ServerboundChatCommandSignedPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;

/**
 * The player's connection: server teleports (the mitigation's safe position follows them), the inventory clicks,
 * hand swaps and drops the mitigation or a staff freeze blocks, and the commands of a frozen player. The click
 * hooks sit right after the hop to the main thread.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerGamePacketListenerMixin {

    private static final String MAIN_THREAD = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread"
            + "(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;"
            + "Lnet/minecraft/server/level/ServerLevel;)V";

    @Shadow
    public ServerPlayer player;

    @Inject(method = "teleport(Lnet/minecraft/world/entity/PositionMoveRotation;Ljava/util/Set;)V", at = @At("TAIL"))
    private void prisma$teleport(PositionMoveRotation destination, Set<Relative> relatives, CallbackInfo ci) {
        FabricEvents.teleported(player);
    }

    @Inject(method = "handleContainerClick", at = @At(value = "INVOKE", target = MAIN_THREAD, shift = At.Shift.AFTER),
            cancellable = true)
    private void prisma$containerClick(ServerboundContainerClickPacket packet, CallbackInfo ci) {
        if (!FabricEvents.allowClick(player)) {
            player.containerMenu.sendAllDataToRemote();
            ci.cancel();
        }
    }

    @Inject(method = "handlePlayerAction", at = @At(value = "INVOKE", target = MAIN_THREAD, shift = At.Shift.AFTER),
            cancellable = true)
    private void prisma$playerAction(ServerboundPlayerActionPacket packet, CallbackInfo ci) {
        ServerboundPlayerActionPacket.Action action = packet.getAction();
        boolean swap = action == ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND;
        boolean drop = action == ServerboundPlayerActionPacket.Action.DROP_ITEM
                || action == ServerboundPlayerActionPacket.Action.DROP_ALL_ITEMS;
        if ((swap || drop) && !FabricEvents.allowPlayerAction(player, drop, swap)) {
            player.inventoryMenu.sendAllDataToRemote();
            ci.cancel();
        }
    }

    /** Commands typed by a player frozen by the staff (/pfreeze): only the allowed ones. Network thread. */
    @Inject(method = "handleChatCommand", at = @At("HEAD"), cancellable = true)
    private void prisma$chatCommand(ServerboundChatCommandPacket packet, CallbackInfo ci) {
        if (!FabricEvents.allowCommand(player, packet.command())) {
            ci.cancel();
        }
    }

    @Inject(method = "handleSignedChatCommand", at = @At("HEAD"), cancellable = true)
    private void prisma$signedChatCommand(ServerboundChatCommandSignedPacket packet, CallbackInfo ci) {
        if (!FabricEvents.allowCommand(player, packet.command())) {
            ci.cancel();
        }
    }
}
