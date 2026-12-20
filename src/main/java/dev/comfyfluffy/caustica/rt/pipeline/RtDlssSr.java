package dev.comfyfluffy.caustica.rt.pipeline;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.mixin.GpuDeviceAccessor;
import dev.comfyfluffy.caustica.ngx.NgxLibrary;
import dev.comfyfluffy.caustica.ngx.NgxRuntime;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import org.lwjgl.vulkan.VK10;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * DLSS Super Resolution fallback used when Ray Reconstruction is disabled or unavailable. It upscales
 * the same scene-linear path-traced color + hardware reversed-Z depth + motion vectors that the RR
 * path uses, without denoising. Shares NGX initialization through {@link NgxRuntime}. The SR render
 * preset comes from {@link CausticaConfig.Rt.DlssSr#PRESET} and recreates the feature when it changes.
 */
public final class RtDlssSr {
    public static final RtDlssSr INSTANCE = new RtDlssSr();

    // Same input conventions as RtDlssRr: scene-linear ACEScg HDR color, low-resolution unjittered
    // motion vectors in render pixels, reversed-Z depth and NGX auto-exposure.
    private static final int FEATURE_FLAG_IS_HDR = 1 << 0;
    private static final int FEATURE_FLAG_MV_LOW_RES = 1 << 1;
    private static final int FEATURE_FLAG_DEPTH_INVERTED = 1 << 3;
    private static final int FEATURE_FLAG_AUTO_EXPOSURE = 1 << 6;
    private static final int FEATURE_FLAGS = FEATURE_FLAG_IS_HDR | FEATURE_FLAG_MV_LOW_RES
            | FEATURE_FLAG_DEPTH_INVERTED | FEATURE_FLAG_AUTO_EXPOSURE;

    private NgxLibrary lib;
    private MemorySegment feature = MemorySegment.NULL;
    private boolean initialized;
    private boolean failed;
    private boolean loggedAvailable;
    private int featureRenderWidth = -1;
    private int featureRenderHeight = -1;
    private int featureDisplayWidth = -1;
    private int featureDisplayHeight = -1;
    private int featureQuality = Integer.MIN_VALUE;
    private int featurePreset = Integer.MIN_VALUE;
    private boolean resetHistory;
    private long lastFrameNanos;

    private RtDlssSr() {
    }

    public boolean hasFailed() {
        return failed;
    }

    public boolean isReady() {
        return initialized && !failed && !isNull(feature);
    }

    public int quality() {
        return CausticaConfig.Rt.DlssRr.QUALITY.value();
    }

    // 0 = let the SR DLL pick its per-mode default preset; J/K/L/M apply the chosen preset to every quality
    // mode (ngxshim_create_dlss writes the same value into all six per-mode preset parameters).
    private static int renderPreset() {
        return CausticaConfig.Rt.DlssSr.PRESET.value();
    }

    /**
     * Ask NGX for the optimal SR render size. Returns null when SR is unavailable or already failed,
     * and marks the fallback failed so the caller can continue with a linear display-res blit.
     */
    public int[] queryOptimalRenderSize(int displayWidth, int displayHeight) {
        if (failed) {
            return null;
        }
        if (!(((GpuDeviceAccessor) RenderSystem.getDevice()).caustica$getBackend() instanceof VulkanDevice device)) {
            return null;
        }
        try {
            ensureInitialized(device);
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment outWidth = arena.allocate(ValueLayout.JAVA_INT);
                MemorySegment outHeight = arena.allocate(ValueLayout.JAVA_INT);
                MemorySegment outSharpness = arena.allocate(ValueLayout.JAVA_FLOAT);
                int rc = lib.queryOptimal(displayWidth, displayHeight, quality(), outWidth, outHeight, outSharpness);
                if (NgxRuntime.ngxFailed(rc)) {
                    throw new IllegalStateException("ngxshim_query_optimal failed: 0x" + Integer.toHexString(rc));
                }
                int renderWidth = outWidth.get(ValueLayout.JAVA_INT, 0);
                int renderHeight = outHeight.get(ValueLayout.JAVA_INT, 0);
                if (renderWidth <= 0 || renderHeight <= 0) {
                    throw new IllegalStateException(
                            "ngxshim_query_optimal returned invalid render size " + renderWidth + "x" + renderHeight);
                }
                return new int[] {renderWidth, renderHeight};
            }
        } catch (Throwable t) {
            failed = true;
            CausticaMod.LOGGER.error("DLSS-SR unavailable; RT composite keeps the linear fallback", t);
            return null;
        }
    }

    /**
     * Create or refresh the SR feature for the given resolutions inside the supplied recording command
     * buffer. Returns false and disables this fallback on failure.
     */
    public boolean ensureFeature(long cmd, int renderWidth, int renderHeight, int displayWidth, int displayHeight) {
        if (failed) {
            return false;
        }
        if (!(((GpuDeviceAccessor) RenderSystem.getDevice()).caustica$getBackend() instanceof VulkanDevice device)) {
            return false;
        }
        try {
            ensureInitialized(device);
            int quality = quality();
            int preset = renderPreset();
            if (featureRenderWidth != renderWidth || featureRenderHeight != renderHeight
                    || featureDisplayWidth != displayWidth || featureDisplayHeight != displayHeight
                    || featureQuality != quality || featurePreset != preset || isNull(feature)) {
                releaseFeature(device);
                feature = lib.createDlss(cmd, renderWidth, renderHeight, displayWidth, displayHeight,
                        quality, FEATURE_FLAGS, preset);
                if (isNull(feature)) {
                    throw new IllegalStateException("ngxshim_create_dlss failed: last=0x"
                            + Integer.toHexString(lib.lastResult()));
                }
                featureRenderWidth = renderWidth;
                featureRenderHeight = renderHeight;
                featureDisplayWidth = displayWidth;
                featureDisplayHeight = displayHeight;
                featureQuality = quality;
                featurePreset = preset;
                resetHistory = true;
                CausticaMod.LOGGER.info("DLSS-SR feature created: {}x{} -> {}x{} (quality {}, preset {})",
                        renderWidth, renderHeight, displayWidth, displayHeight, quality, preset);
            }
            return true;
        } catch (Throwable t) {
            failed = true;
            CausticaMod.LOGGER.error("DLSS-SR setup failed; RT composite keeps the linear fallback", t);
            return false;
        }
    }

    /**
     * Evaluate DLSS-SR into {@code out}. {@code jitterX}/{@code jitterY} use the same sign convention
     * as {@link RtDlssRr#evaluate}; motion vectors are already in render-pixel units.
     */
    public boolean evaluate(long cmd, RtImage color, RtImage depth, RtImage motion, RtImage out,
                            int renderWidth, int renderHeight, int displayWidth, int displayHeight,
                            float jitterX, float jitterY) {
        if (!isReady()) {
            return false;
        }
        try {
            long now = System.nanoTime();
            float frameMs = lastFrameNanos == 0 ? 16.6f
                    : Math.clamp((now - lastFrameNanos) / 1_000_000.0f, 0.1f, 200.0f);
            lastFrameNanos = now;
            int rc = lib.evaluate(cmd, feature,
                    color.view, color.image, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    depth.view, depth.image, VK10.VK_FORMAT_R32_SFLOAT,
                    motion.view, motion.image, VK10.VK_FORMAT_R16G16_SFLOAT,
                    out.view, out.image, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    renderWidth, renderHeight, displayWidth, displayHeight,
                    jitterX, jitterY, 1.0f, 1.0f, resetHistory ? 1 : 0, frameMs);
            resetHistory = false;
            if (NgxRuntime.ngxFailed(rc)) {
                throw new IllegalStateException("ngxshim_evaluate failed: 0x" + Integer.toHexString(rc)
                        + " last=0x" + Integer.toHexString(lib.lastResult()));
            }
            return true;
        } catch (Throwable t) {
            failed = true;
            CausticaMod.LOGGER.error("DLSS-SR evaluate failed; RT composite falls back to linear upscale", t);
            return false;
        }
    }

    private void ensureInitialized(VulkanDevice device) {
        if (initialized) {
            return;
        }
        lib = NgxRuntime.INSTANCE.acquire(device);
        if (lib == null) {
            throw new IllegalStateException("NGX runtime unavailable; DLSS-SR cannot initialize");
        }
        boolean available = lib.dlssAvailable();
        if (!loggedAvailable) {
            loggedAvailable = true;
            CausticaMod.LOGGER.info("DLSS Super Resolution available: {}", available);
        }
        if (!available) {
            throw new IllegalStateException("DLSS Super Resolution is not available on this system");
        }
        initialized = true;
    }

    /** Release the SR feature without shutting down the shared NGX runtime. */
    public void destroy() {
        if (RenderSystem.getDevice() != null
                && ((GpuDeviceAccessor) RenderSystem.getDevice()).caustica$getBackend() instanceof VulkanDevice device) {
            releaseFeature(device);
        }
        initialized = false;
        lib = null;
    }

    private void releaseFeature(VulkanDevice device) {
        if (!isNull(feature)) {
            RtContext ctx = RtContext.currentOrNull();
            if (ctx != null && ctx.device() == device) {
                ctx.waitIdle();
            } else {
                VK10.vkDeviceWaitIdle(device.vkDevice());
            }
            lib.release(feature);
            feature = MemorySegment.NULL;
        }
        featureRenderWidth = -1;
        featureRenderHeight = -1;
        featureDisplayWidth = -1;
        featureDisplayHeight = -1;
        featureQuality = Integer.MIN_VALUE;
        featurePreset = Integer.MIN_VALUE;
    }

    private static boolean isNull(MemorySegment segment) {
        return segment == null || segment.equals(MemorySegment.NULL);
    }
}
