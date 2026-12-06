package dev.prisma.aimrec;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Prisma Aim Recorder: records how the player aims, for the PrismaAC bench. Client only and passive. The toggle
 * key (F8 by default, changeable in Controls) starts and stops recording; "REC" shows on screen while it records.
 */
public final class AimRec implements ClientModInitializer {
    static final Logger LOG = LoggerFactory.getLogger("aimrec");
    private static final int REC_COLOR = 0xFFFF3B3B;

    private static KeyMapping toggleKey;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyMapping("key.aimrec.toggle",
                InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F8, KeyMapping.Category.MISC));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (toggleKey.consumeClick()) {
                Recorder.toggle(mc);
            }
            Recorder.tick();
        });
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("aimrec", "rec"), (graphics, delta) -> {
            if (Recorder.recording()) {
                graphics.drawString(Minecraft.getInstance().font, "REC", 4, 4, REC_COLOR, true);
            }
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(mc -> Recorder.shutdown());
    }
}
