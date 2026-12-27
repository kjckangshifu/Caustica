package dev.comfyfluffy.caustica.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.comfyfluffy.caustica.client.VanillaRenderController;
import dev.comfyfluffy.caustica.client.WorldRenderScaler;
import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.RtReflex;
import dev.comfyfluffy.caustica.rt.RtUiOverlay;
import dev.comfyfluffy.caustica.rt.overlay.RtWorldOverlay;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Brackets the frame's level-rendering window, captures the level projection, and routes the
 * hand/screen-effect/UI render passes into the shared overlay target.
 *
 * <p>{@code render()} drives the frame; {@code renderLevel()} draws the level and then its 3D HUD. The
 * RT composite runs once after the HUD projection is established and before the hand. The whole 3D-HUD
 * block is wrapped in the overlay redirect so Renderpearl passes created inside it target the overlay
 * (see {@link FrontendCommandEncoderMixin}).
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
	@Shadow
	@Final
	private RenderTarget mainRenderTarget;

	@Inject(method = "render()V", at = @At("HEAD"))
	private void caustica$beginOverlayFrame(CallbackInfo ci) {
		RtUiOverlay.beginFrame();
		// Clear the stale HDR-present flag every frame: composite() only runs while a level renders, so on
		// menu frames it would otherwise stay true from the last world frame and present a black HDR image.
		RtComposite.INSTANCE.beginFrame();
		// Reflex RENDERSUBMIT_START: render-graph recording begins here; RENDERSUBMIT_END is set at
		// VulkanGpuSurface.present() HEAD (VulkanGpuSurfaceMixin), just before the real present.
		if (RtReflex.enabled()) {
			long swapchain = RtReflex.INSTANCE.appliedSwapchain();
			if (swapchain != 0L
					&& ((GpuDeviceAccessor) RenderSystem.getDevice()).caustica$getBackend() instanceof VulkanDevice device) {
				RtReflex.INSTANCE.marker(device.vkDevice(), swapchain, RtReflex.MARKER_RENDERSUBMIT_START,
						RtReflex.INSTANCE.currentSimFrameId());
			}
		}
	}

	@Inject(method = "render()V", at = @At("TAIL"))
	private void caustica$endRtFrameStats(CallbackInfo ci) {
		RtComposite.INSTANCE.endFrame();
	}

	@Inject(method = "render()V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GameRenderer;renderLevel()V"))
	private void caustica$beginWorldScale(CallbackInfo ci) {
		WorldRenderScaler.INSTANCE.begin(this.mainRenderTarget);
	}

	@Inject(method = "render()V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/fog/FogRenderer;endFrame()V",
					shift = At.Shift.AFTER))
	private void caustica$endWorldScale(CallbackInfo ci) {
		WorldRenderScaler.INSTANCE.endSafetyNet(this.mainRenderTarget);
	}

	/**
	 * Routes the whole 3D-HUD block (hand, screen effects, debug crosshair) into the shared overlay.
	 * Render passes created while the redirect is active are retargeted by
	 * {@link FrontendCommandEncoderMixin}; the overlay's depth was already cleared by beginOutputRedirect.
	 */
	@WrapOperation(method = "renderLevel()V",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/renderer/GameRenderer;render3dHud(Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lnet/minecraft/client/renderer/state/OptionsRenderState;Z)V"))
	private void caustica$redirectHudToOverlay(GameRenderer self, CameraRenderState cameraState,
			PlayerRenderState playerState, OptionsRenderState optionsState, boolean consistentDepthRequired,
			Operation<Void> original) {
		boolean redirect = RtUiOverlay.enabled();
		if (redirect) {
			RtUiOverlay.beginOutputRedirect(this.mainRenderTarget);
		}
		try {
			original.call(self, cameraState, playerState, optionsState, consistentDepthRequired);
		} finally {
			if (redirect) {
				RtUiOverlay.endOutputRedirect();
			}
		}
	}

	// Capture the frame's camera for the RT composite at the exact point the level projection is built
	// (this projection already includes view bobbing, exactly as rendered). The RT path jitters the
	// primary ray in the shader, so the projection matrix itself is left unmodified — we only read it.
	@ModifyArg(method = "renderLevel()V",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;",
					ordinal = 0),
			index = 0)
	private Matrix4f caustica$captureLevelProjection(Matrix4f projection) {
		if (!VanillaRenderController.rtRuntimeWorkRequested()) {
			return projection;
		}

		var cameraState = this.gameRenderState().levelRenderState.cameraRenderState;
		RtComposite.INSTANCE.captureFrame(projection, cameraState.viewRotationMatrix,
				cameraState.pos.x, cameraState.pos.y, cameraState.pos.z);
		VanillaRenderController.INSTANCE.markProjectionCaptured();
		return projection;
	}

	// Primary end-of-window: right after the 3D-HUD projection is set and before the hand is drawn. The
	// world has fully submitted by this point; composite the RT image, then fold RT world overlays into the
	// shared transparent UI image before the hand, screen effects and GUI add their own layers.
	@Inject(method = "render3dHud(Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lnet/minecraft/client/renderer/state/OptionsRenderState;Z)V",
			at = @At(value = "INVOKE",
					target = "Lcom/mojang/blaze3d/systems/RenderSystem;setProjectionMatrix(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lcom/mojang/blaze3d/ProjectionType;)V",
					shift = At.Shift.AFTER))
	private void caustica$endWorldScaleBeforeHand(CameraRenderState cameraState, PlayerRenderState playerState,
			OptionsRenderState optionsState, boolean consistentDepthRequired, CallbackInfo ci) {
		WorldRenderScaler.INSTANCE.end(this.mainRenderTarget);
		// Fold RT world overlays into the shared transparent UI image before hand/screen effects and the GUI
		// add their own layers. RtUiOverlay then performs the single final blend to SDR/HDR.
		try {
			RtWorldOverlay.INSTANCE.compositeIntoUiOverlay(
					this.mainRenderTarget, RtComposite.INSTANCE.currentGraphicsUse());
		} finally {
			// The block-outline ray query consumes this frame's TLAS. Signal the shared RT frame token only
			// after its transient command buffer has been placed later in the same graphics submission.
			RtComposite.INSTANCE.finishGraphicsUse();
		}
	}

	// GUI window: before GuiRenderer renders, prepare the overlay and activate the GUI redirect so the
	// vanilla GUI and mod HUDs that draw main-target passes (directly or via GameRenderer.mainRenderTarget)
	// land in the overlay. Only the real main target is replaced (see RtUiOverlay.redirectMainTarget).
	@Inject(method = "render()V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/render/GuiRenderer;render()V",
					shift = At.Shift.BEFORE))
	private void caustica$beginGuiRedirect(CallbackInfo ci) {
		if (RtUiOverlay.enabled()) {
			RtUiOverlay.beginGuiRedirect(this.mainRenderTarget);
		}
	}

	@ModifyReturnValue(method = "mainRenderTarget", at = @At("RETURN"))
	private RenderTarget caustica$redirectMainTarget(RenderTarget original) {
		return RtUiOverlay.redirectMainTarget(original);
	}

	// Composite the redirected UI overlay back over the world once the GUI has drawn into it.
	@Inject(method = "render()V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/render/GuiRenderer;render()V",
					shift = At.Shift.AFTER))
	private void caustica$compositeUiOverlay(CallbackInfo ci) {
		RtUiOverlay.endGuiRedirect();
		// DLSS-FG quality: snapshot the main target before the combined UI overlay composites back below.
		// Hand/screen effects, world overlays and GUI are carried by the optional DLSSG UI resource.
		RtComposite.INSTANCE.captureFgHudless(this.mainRenderTarget);
		RtUiOverlay.compositeIfUsed();
	}

	@Shadow
	public abstract net.minecraft.client.renderer.state.GameRenderState gameRenderState();
}
