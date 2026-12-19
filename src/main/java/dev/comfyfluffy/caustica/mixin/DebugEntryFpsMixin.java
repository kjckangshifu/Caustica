package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.client.RtPresentFps;
import net.minecraft.client.gui.components.debug.DebugEntryFps;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Adds Caustica's presented-frame comparison to Minecraft's own F3 FPS line. */
@Mixin(DebugEntryFps.class)
public abstract class DebugEntryFpsMixin {
    @ModifyArg(method = "display",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/components/debug/DebugScreenDisplayer;addPriorityLine(Ljava/lang/String;)V"))
    private String caustica$appendPresentedFps(String vanillaFpsLine) {
        return RtPresentFps.augment(vanillaFpsLine);
    }
}
