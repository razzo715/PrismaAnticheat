package dev.prisma.ac.fabric.mixin;

import dev.prisma.ac.fabric.FabricEvents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Collection;

/**
 * The totem of undying (the plugin's EntityResurrectEvent): the pop, and the autototem test's protection. The effect
 * callbacks: the effect map has already changed when they run, and the player's override sends the change
 * to the client only after them.
 */
@Mixin(LivingEntity.class)
public abstract class LivingEntityMixin {

    @Inject(method = "checkTotemDeathProtection", at = @At("RETURN"), cancellable = true)
    private void prisma$totem(DamageSource source, CallbackInfoReturnable<Boolean> cir) {
        if (!((Object) this instanceof ServerPlayer player)) {
            return;
        }
        if (cir.getReturnValueZ()) {
            FabricEvents.onTotemPop(player);
        } else if (!source.is(DamageTypeTags.BYPASSES_INVULNERABILITY) && FabricEvents.protectTotem(player)) {
            cir.setReturnValue(true);
        }
    }

    @Inject(method = "onEffectAdded", at = @At("HEAD"))
    private void prisma$effectAdded(MobEffectInstance effect, Entity source, CallbackInfo ci) {
        if ((Object) this instanceof ServerPlayer player) {
            FabricEvents.onEffectsChanged(player);
        }
    }

    @Inject(method = "onEffectUpdated", at = @At("HEAD"))
    private void prisma$effectUpdated(MobEffectInstance effect, boolean reapply, Entity source, CallbackInfo ci) {
        if ((Object) this instanceof ServerPlayer player) {
            FabricEvents.onEffectsChanged(player);
        }
    }

    @Inject(method = "onEffectsRemoved", at = @At("HEAD"))
    private void prisma$effectsRemoved(Collection<MobEffectInstance> effects, CallbackInfo ci) {
        if ((Object) this instanceof ServerPlayer player) {
            FabricEvents.onEffectsChanged(player);
        }
    }
}
