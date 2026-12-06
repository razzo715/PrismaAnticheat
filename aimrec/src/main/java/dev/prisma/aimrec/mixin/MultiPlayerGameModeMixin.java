package dev.prisma.aimrec.mixin;

import dev.prisma.aimrec.Recorder;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.component.PiercingWeapon;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Notes every attack the client sends, before it is sent (so the charge is still the one it uses). Reads only. */
@Mixin(MultiPlayerGameMode.class)
abstract class MultiPlayerGameModeMixin {
    @Inject(method = "attack", at = @At("HEAD"))
    private void aimrec$attack(Player player, Entity target, CallbackInfo ci) {
        Recorder.attack(player, target);
    }

    @Inject(method = "piercingAttack", at = @At("HEAD"))
    private void aimrec$piercingAttack(PiercingWeapon weapon, CallbackInfo ci) {
        Recorder.piercing();
    }
}
