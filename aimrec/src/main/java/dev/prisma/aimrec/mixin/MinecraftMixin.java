package dev.prisma.aimrec.mixin;

import dev.prisma.aimrec.Recorder;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Brackets the attack key handling, so a swing that sent no attack can be written as a miss. Reads only. */
@Mixin(Minecraft.class)
abstract class MinecraftMixin {
    @Inject(method = "startAttack", at = @At("HEAD"))
    private void aimrec$attackStart(CallbackInfoReturnable<Boolean> cir) {
        Recorder.attackStart((Minecraft) (Object) this);
    }

    @Inject(method = "startAttack", at = @At("RETURN"))
    private void aimrec$attackEnd(CallbackInfoReturnable<Boolean> cir) {
        Recorder.attackEnd();
    }
}
