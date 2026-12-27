package dev.comfyfluffy.caustica.mixin;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import dev.comfyfluffy.caustica.rt.RtUiOverlay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import java.util.ArrayList;
import java.util.List;

/**
 * Retargets color/depth render passes created while {@link RtUiOverlay} is redirecting the 3D HUD.
 * Renderpearl 26.4 replaced the global output-texture overrides with explicit pass attachments, so the
 * redirect is applied at pass creation: matching attachments are replaced by the overlay's views while
 * load/store/clear behavior and the pass layout stay unchanged.
 */
@Mixin(FrontendCommandEncoder.class)
public abstract class FrontendCommandEncoderMixin {
    @ModifyVariable(
            method = "createRenderPass(Lcom/mojang/renderpearl/api/commands/RenderPassDescriptor;)Lcom/mojang/renderpearl/api/commands/RenderPass;",
            at = @At("HEAD"),
            argsOnly = true)
    private RenderPassDescriptor caustica$redirectOverlayPass(RenderPassDescriptor descriptor) {
        TextureTarget overlay = RtUiOverlay.outputRedirectTarget();
        if (overlay == null || overlay.getColorTextureView() == null || overlay.getDepthTextureView() == null) {
            return descriptor;
        }
        if (descriptor.layout().attachmentFormats().isEmpty()
                || !descriptor.layout().attachmentFormats().getFirst().hasColorAspect()) {
            return descriptor; // leave depth-only passes (e.g. 3D HUD depth integration) on their target
        }
        // Only retarget passes that actually draw into the real main target. Mods frequently create their own
        // offscreen color targets during the same window (e.g. Xaero renders its minimap into an
        // ImprovedFramebuffer by swapping GameRenderer.mainRenderTarget); those must stay on their own
        // textures or their content ends up stretched across the overlay.
        boolean targetsMain = false;
        for (RenderPassDescriptor.Attachment attachment : descriptor.attachments()) {
            if (RtUiOverlay.isRedirectSource(attachment.textureView())) {
                targetsMain = true;
                break;
            }
        }
        if (!targetsMain) {
            return descriptor;
        }

        List<RenderPassDescriptor.Attachment> attachments = new ArrayList<>(descriptor.attachments().size());
        for (RenderPassDescriptor.Attachment attachment : descriptor.attachments()) {
            GpuTextureView view = attachment.textureView();
            GpuTextureView replacement = view.texture().getFormat().hasColorAspect()
                    ? overlay.getColorTextureView()
                    : overlay.getDepthTextureView();
            attachments.add(new RenderPassDescriptor.Attachment(
                    replacement, attachment.load(), attachment.store(), attachment.clearValue()));
        }
        return new RenderPassDescriptor(
                descriptor.label(), descriptor.layout(), attachments, descriptor.renderArea());
    }
}
