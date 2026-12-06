package dev.prisma.aimrec.mixin;

import dev.prisma.aimrec.Recorder;
import net.minecraft.client.KeyMapping;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Notes the moment the attack or use key goes down or up (between frames, at input time). Reads only. */
@Mixin(KeyMapping.class)
abstract class KeyMappingMixin {
    @Shadow
    public abstract boolean isDown();

    @Inject(method = "setDown", at = @At("HEAD"))
    private void aimrec$setDown(boolean down, CallbackInfo ci) {
        if (isDown() != down) {
            Recorder.key((KeyMapping) (Object) this, down);
        }
    }
}
