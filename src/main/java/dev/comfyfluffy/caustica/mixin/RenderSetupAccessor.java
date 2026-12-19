package dev.comfyfluffy.caustica.mixin;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;
import java.util.function.Function;

/**
 * Exposes {@link RenderSetup}'s package-private {@code textures} map (sampler name → texture binding).
 * The value type {@code RenderSetup.TextureBinding} is package-private, so it's returned raw and its
 * public {@code location()} accessor is invoked reflectively by the caller. Used to recover a render
 * type's {@code Sampler0} texture Identifier for LabPBR {@code _n}/{@code _s} lookup.
 *
 * <p>Also exposes the package-private {@code pipeline} so the entity collector can classify a render
 * type as alpha-blended (translucent) — via the pipeline's color-target blend function — for stochastic
 * entity transparency (slime / sulfur-cube shells, ghosts, …).
 */
@Mixin(RenderSetup.class)
public interface RenderSetupAccessor {
    @Accessor("textures")
    Map<String, ?> caustica$textures();

    @Accessor("pipelineProvider")
    Function<OitStage, RenderPipeline> caustica$pipelineProvider();
}
