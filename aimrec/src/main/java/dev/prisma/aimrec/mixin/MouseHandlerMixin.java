package dev.prisma.aimrec.mixin;

import dev.prisma.aimrec.Recorder;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Reads the frame's mouse counts before the game turns the player, and writes the frame row after. Reads only. */
@Mixin(MouseHandler.class)
abstract class MouseHandlerMixin {
    @Shadow
    private double accumulatedDX;
    @Shadow
    private double accumulatedDY;

    @Inject(method = "handleAccumulatedMovement", at = @At("HEAD"))
    private void aimrec$beforeTurn(CallbackInfo ci) {
        Recorder.mouseBefore(accumulatedDX, accumulatedDY);
    }

    @Inject(method = "handleAccumulatedMovement", at = @At("TAIL"))
    private void aimrec$afterTurn(CallbackInfo ci) {
        Recorder.frame();
    }
}
