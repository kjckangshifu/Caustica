package dev.comfyfluffy.caustica.rt;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.nrd.NrdLibrary;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.pipeline.RtBindings;
import net.fabricmc.loader.api.FabricLoader;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBindingFlagsCreateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static dev.comfyfluffy.caustica.rt.RtContext.check;

/**
 * NVIDIA Real-Time Denoisers (REBLUR diffuse+specular) on the DLSS Super Resolution path.
 *
 * <p>Drives {@code NRD.dll} through {@link NrdLibrary} (FFM) and records the resulting compute
 * dispatches with raw Vulkan. An NRD instance owns a fixed set of pool images and app textures for
 * its whole lifetime: resolution changes rebuild the instance (RT composite rebuilds it from
 * {@code ensureOutput}). The library produces the same dispatch list every frame (24 clears + 8
 * REBLUR passes for 4.17.3), so one descriptor set per dispatch is built once and reused; only the
 * 864-byte constants blob is streamed through a host-visible ring, selected per dispatch with a
 * dynamic UBO offset.
 *
 * <p>Vulkan binding layout expected by NRD's embedded SPIR-V (values from {@code LibraryDesc} /
 * {@code InstanceDesc}): set 0 holds sampled images at {@code 20..37} and storage images at
 * {@code 3..9} (partially bound); set 1 holds immutable samplers at {@code 0..1} and a dynamic
 * uniform buffer at {@code 2}.
 *
 * <p>Conventions: NRD's math assumes a D3D-style uv origin (v=0 is the top row, mapping to ndc.y=+1
 * for a projection with positive m11). Caustica's world trace maps row 0 to ndc.y=-1, so the
 * projection written to NRD has its clip-y row negated; see {@link #denoise}.
 */
public final class RtNrd {
    /** Denoising range in world units; must match the value the composite pass compares against. */
    public static final float DENOISING_RANGE = 500000f;

    private static final int DENOISER_ID = 1;
    private static final int SIGMA_ID = 2;
    private static final int CB_SLOTS_PER_FRAME = 8;
    private static final int CB_FRAME_RING = 8;
    private static final int THREAD_GROUP = 8;

    private static final String SHADER_DIR = "/caustica/shaders/pipelines/nrd/";
    private static final String PREPARE_SHADER = "prepare.comp.spv";
    private static final String COMPOSITE_SHADER = "composite.comp.spv";

    // ---- Shared native library ----
    private static NrdLibrary sharedLibrary;
    private static boolean libraryUnavailable;

    // ---- Creation inputs ----
    private final RtContext ctx;
    private final int width;
    private final int height;
    // Not owned: bound from RtComposite (world-pipeline outputs / trace color).
    private final RtImage diffSignal;
    private final RtImage specSignal;
    private final RtImage viewZ;
    private final RtImage gNormal;
    private final RtImage gMotion;
    private final RtImage gAlbedo;
    private final RtImage shadowTerm;
    private final RtImage penumbra;
    private final RtImage traceColor;

    // ---- NRD native state ----
    private NrdLibrary lib;
    private Arena arena;
    private MemorySegment instance;
    private NrdLibrary.InstanceDesc desc;
    private MemorySegment commonSettings;
    private MemorySegment identifiers;
    private MemorySegment outDescs;
    private MemorySegment outCount;
    private int cbBinding;
    private int sampledBase;
    private int storageBase;
    private int perSetSampled;
    private int perSetStorage;
    private int cbMaxDataSize;

    // ---- Owned images ----
    private RtImage nrdMv;
    private RtImage nrdNormalRough;
    private RtImage denoisedDiff;
    private RtImage denoisedSpec;
    private RtImage nrdShadow;
    private RtImage[] permanentPool = new RtImage[0];
    private RtImage[] transientPool = new RtImage[0];

    // ---- Vulkan state ----
    private long nearestSampler;
    private long linearSampler;
    private long resourceSetLayout;
    private long commonSetLayout;
    private long nrdLayout;
    private long[] pipelines = new long[0];
    private long commonSet;
    private long dispatchPool;
    private long[] dispatchSets = new long[0];
    private int[] dispatchSignature = new int[0];
    private RtBuffer cbBuffer;
    private long cbStride;
    private int cbFrameRing;

    private long prepareLayout;
    private long preparePipeline;
    private long preparePool;
    private long prepareSet;

    private long compositeLayout;
    private long compositePipeline;
    private long compositePool;
    private long compositeSet;

    // ---- Per-frame settings state ----
    private final Matrix4f tmpViewToClip = new Matrix4f();
    private final Matrix4f tmpPrevViewToClip = new Matrix4f();
    private final Matrix4f tmpWorldToViewPrev = new Matrix4f();
    private final Matrix4f prevViewToClip = new Matrix4f();
    private final Matrix4f prevWorldToView = new Matrix4f();
    private float lastJitterXUv;
    private float lastJitterYUv;
    private int frameIndex;
    private boolean historyValid;
    private boolean destroyed;

    private RtNrd(RtContext ctx, int width, int height, RtImage diffSignal, RtImage specSignal,
                  RtImage viewZ, RtImage gNormal, RtImage gMotion, RtImage gAlbedo, RtImage shadowTerm,
                  RtImage penumbra, RtImage traceColor) {
        this.ctx = ctx;
        this.width = width;
        this.height = height;
        this.diffSignal = diffSignal;
        this.specSignal = specSignal;
        this.viewZ = viewZ;
        this.gNormal = gNormal;
        this.gMotion = gMotion;
        this.gAlbedo = gAlbedo;
        this.shadowTerm = shadowTerm;
        this.penumbra = penumbra;
        this.traceColor = traceColor;
        this.identifiers = MemorySegment.NULL;
        this.outDescs = MemorySegment.NULL;
        this.outCount = MemorySegment.NULL;
    }

    /**
     * Build an NRD instance for the given render size and bind the app images. The signal images,
     * guides, viewZ and trace color remain owned by {@link RtComposite}.
     *
     * @throws IllegalStateException if the NRD runtime or a required image format is unavailable
     */
    public static RtNrd create(RtContext ctx, int width, int height,
                               RtImage diffSignal, RtImage specSignal, RtImage viewZ,
                               RtImage gNormal, RtImage gMotion, RtImage gAlbedo,
                               RtImage shadowTerm, RtImage penumbra, RtImage traceColor) {
        NrdLibrary lib = sharedLibrary();
        RtNrd nrd = new RtNrd(ctx, width, height, diffSignal, specSignal, viewZ, gNormal, gMotion, gAlbedo,
                shadowTerm, penumbra, traceColor);
        try {
            nrd.init(lib);
            return nrd;
        } catch (Throwable t) {
            try {
                ctx.waitIdle();
            } catch (Throwable ignored) {
            }
            nrd.releaseNative();
            if (t instanceof RuntimeException re) {
                throw re;
            }
            if (t instanceof Error err) {
                throw err;
            }
            throw new IllegalStateException("NRD create failed", t);
        }
    }

    private void init(NrdLibrary library) {
        this.lib = library;
        VkDevice vk = ctx.vk();
        Arena a = Arena.ofShared();
        this.arena = a;
        {
            this.instance = createInstance(library, a);
            MemorySegment libDesc = library.libraryDesc();
            this.desc = NrdLibrary.readInstanceDesc(library.instanceDesc(instance));
            int samplerOffset = NrdLibrary.samplerOffset(libDesc);
            int textureOffset = NrdLibrary.textureOffset(libDesc);
            int constantBufferOffset = NrdLibrary.constantBufferOffset(libDesc);
            int storageOffset = NrdLibrary.storageOffset(libDesc);
            if (desc.resourcesSpace() != 0 || desc.cbSpace() != 1) {
                throw new IllegalStateException("Unexpected NRD register spaces: resources="
                        + desc.resourcesSpace() + " cb/samplers=" + desc.cbSpace());
            }
            this.sampledBase = textureOffset + desc.resourcesBaseRegister();
            this.storageBase = storageOffset + desc.resourcesBaseRegister();
            this.cbBinding = constantBufferOffset + desc.cbRegister();
            int samplerBindingBase = samplerOffset + desc.samplersBaseRegister();
            this.perSetSampled = desc.poolLimits().perSetTextures();
            this.perSetStorage = desc.poolLimits().perSetStorageTextures();
            this.cbMaxDataSize = desc.cbMaxDataSize();
            if (desc.samplersNum() != 2) {
                throw new IllegalStateException("Unexpected NRD sampler count: " + desc.samplersNum());
            }

            this.commonSettings = NrdLibrary.newCommonSettings(a);
            this.identifiers = a.allocate(ValueLayout.JAVA_INT, 8);
            this.identifiers.set(ValueLayout.JAVA_INT, 0, DENOISER_ID);
            this.identifiers.set(ValueLayout.JAVA_INT, 4, SIGMA_ID);
            this.outDescs = a.allocate(ValueLayout.ADDRESS);
            this.outCount = a.allocate(ValueLayout.JAVA_INT);

            // Reblur settings: defaults + 3x3 hit-distance reconstruction, required for the probabilistic
            // diffuse/specular split (prepare writes 0 normalized hit distance for the skipped lobe).
            MemorySegment reblur = NrdLibrary.newReblurSettings(a);
            reblur.set(ValueLayout.JAVA_BYTE, NrdLibrary.RS_HIT_DISTANCE_RECONSTRUCTION_MODE,
                    (byte) NrdLibrary.HIT_DISTANCE_RECONSTRUCTION_AREA_3X3);
            reblur.set(ValueLayout.JAVA_FLOAT, NrdLibrary.RS_DIFFUSE_PREPASS_BLUR_RADIUS,
                    CausticaConfig.Rt.Nrd.DIFFUSE_PREPASS_BLUR_RADIUS.value());
            reblur.set(ValueLayout.JAVA_FLOAT, NrdLibrary.RS_SPECULAR_PREPASS_BLUR_RADIUS,
                    CausticaConfig.Rt.Nrd.SPECULAR_PREPASS_BLUR_RADIUS.value());
            reblur.set(ValueLayout.JAVA_FLOAT, NrdLibrary.RS_MAX_BLUR_RADIUS,
                    CausticaConfig.Rt.Nrd.MAX_BLUR_RADIUS.value());
            reblur.set(ValueLayout.JAVA_INT, NrdLibrary.RS_MAX_ACCUMULATED_FRAME_NUM,
                    CausticaConfig.Rt.Nrd.MAX_ACCUMULATED_FRAMES.value());
            CausticaMod.LOGGER.info("NRD REBLUR tuning: prepass blur {}/{}px, max blur {}px, max accumulated frames {}",
                    CausticaConfig.Rt.Nrd.DIFFUSE_PREPASS_BLUR_RADIUS.value(),
                    CausticaConfig.Rt.Nrd.SPECULAR_PREPASS_BLUR_RADIUS.value(),
                    CausticaConfig.Rt.Nrd.MAX_BLUR_RADIUS.value(),
                    CausticaConfig.Rt.Nrd.MAX_ACCUMULATED_FRAMES.value());
            library.setDenoiserSettings(instance, DENOISER_ID, reblur);
            // SIGMA shadow denoiser: default plane sensitivity (0.02) and 5 stabilized frames.
            MemorySegment sigma = NrdLibrary.newSigmaSettings(a);
            library.setDenoiserSettings(instance, SIGMA_ID, sigma);

            this.nrdMv = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R16G16_SFLOAT,
                    "NRD motion " + width + "x" + height);
            this.nrdNormalRough = ctx.createStorageImage(width, height,
                    VK10.VK_FORMAT_A2B10G10R10_UNORM_PACK32, "NRD normal roughness " + width + "x" + height);
            this.denoisedDiff = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "NRD diffuse output " + width + "x" + height);
            this.denoisedSpec = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "NRD specular output " + width + "x" + height);
            this.nrdShadow = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R16_SFLOAT,
                    "NRD shadow " + width + "x" + height);
            this.permanentPool = createPool(ctx, desc.permanentPool(), width, height, "NRD perm");
            this.transientPool = createPool(ctx, desc.transientPool(), width, height, "NRD trans");

            // Probe constants: valid sizes/jitter/identities, so the library reports its dispatch list.
            probeSetCommonSettings();
            List<NrdLibrary.Dispatch> probeDispatches = fetchDispatches();

            try (MemoryStack stack = MemoryStack.stackPush()) {
                createSamplers(vk, stack);
                createNrdLayout(vk, stack, samplerBindingBase);
                createNrdPipelines(vk, stack);
                createConstantBuffer(stack);
                createPreparePass(vk, stack);
                createCompositePass(vk, stack);
                createDispatchSets(vk, stack, probeDispatches);
            }
            this.dispatchSignature = signatureOf(probeDispatches);
        }
    }

    private static MemorySegment createInstance(NrdLibrary library, Arena arena) {
        MemorySegment creation = NrdLibrary.writeInstanceCreationDesc(arena,
                new NrdLibrary.DenoiserDesc(DENOISER_ID, NrdLibrary.DENOISER_REBLUR_DIFFUSE_SPECULAR),
                new NrdLibrary.DenoiserDesc(SIGMA_ID, NrdLibrary.DENOISER_SIGMA_SHADOW));
        MemorySegment out = arena.allocate(ValueLayout.ADDRESS);
        return library.createInstance(creation, out);
    }

    private static RtImage[] createPool(RtContext ctx, List<NrdLibrary.PoolTexture> pool, int width, int height,
                                        String prefix) {
        RtImage[] images = new RtImage[pool.size()];
        for (int i = 0; i < pool.size(); i++) {
            NrdLibrary.PoolTexture t = pool.get(i);
            int ds = Math.max(1, t.downsampleFactor());
            int w = Math.max(1, (width + ds - 1) / ds);
            int h = Math.max(1, (height + ds - 1) / ds);
            images[i] = ctx.createStorageImage(w, h, vkFormat(t.format()),
                    prefix + "[" + i + "] " + w + "x" + h + " fmt=" + t.format());
        }
        return images;
    }

    private static int vkFormat(int nrdFormat) {
        switch (nrdFormat) {
            case 0: return VK10.VK_FORMAT_R8_UNORM;
            case 1: return VK10.VK_FORMAT_R8_SNORM;
            case 4: return VK10.VK_FORMAT_R8G8_UNORM;
            case 5: return VK10.VK_FORMAT_R8G8_SNORM;
            case 8: return VK10.VK_FORMAT_R8G8B8A8_UNORM;
            case 9: return VK10.VK_FORMAT_R8G8B8A8_SNORM;
            case 12: return VK10.VK_FORMAT_R8G8B8A8_SRGB;
            case 15: return VK10.VK_FORMAT_R16_UINT;
            case 17: return VK10.VK_FORMAT_R16_SFLOAT;
            case 22: return VK10.VK_FORMAT_R16G16_SFLOAT;
            case 27: return VK10.VK_FORMAT_R16G16B16A16_SFLOAT;
            case 28: return VK10.VK_FORMAT_R32_UINT;
            case 30: return VK10.VK_FORMAT_R32_SFLOAT;
            case 40: return VK10.VK_FORMAT_A2B10G10R10_UNORM_PACK32;
            default: throw new IllegalStateException("Unsupported NRD pool format enum " + nrdFormat);
        }
    }

    private void probeSetCommonSettings() {
        MemorySegment s = commonSettings;
        writeIdentity(s, NrdLibrary.CS_VIEW_TO_CLIP);
        writeIdentity(s, NrdLibrary.CS_VIEW_TO_CLIP_PREV);
        writeIdentity(s, NrdLibrary.CS_WORLD_TO_VIEW);
        writeIdentity(s, NrdLibrary.CS_WORLD_TO_VIEW_PREV);
        writeIdentity(s, NrdLibrary.CS_WORLD_PREV_TO_WORLD);
        s.set(ValueLayout.JAVA_FLOAT, NrdLibrary.CS_MOTION_VECTOR_SCALE, 1f);
        s.set(ValueLayout.JAVA_FLOAT, NrdLibrary.CS_MOTION_VECTOR_SCALE + 4, 1f);
        s.set(ValueLayout.JAVA_FLOAT, NrdLibrary.CS_MOTION_VECTOR_SCALE + 8, 1f);
        s.set(ValueLayout.JAVA_FLOAT, NrdLibrary.CS_CAMERA_JITTER, 0f);
        s.set(ValueLayout.JAVA_FLOAT, NrdLibrary.CS_CAMERA_JITTER + 4, 0f);
        s.set(ValueLayout.JAVA_FLOAT, NrdLibrary.CS_CAMERA_JITTER_PREV, 0f);
        s.set(ValueLayout.JAVA_FLOAT, NrdLibrary.CS_CAMERA_JITTER_PREV + 4, 0f);
        for (int off : new int[]{NrdLibrary.CS_RESOURCE_SIZE, NrdLibrary.CS_RESOURCE_SIZE_PREV,
                NrdLibrary.CS_RECT_SIZE, NrdLibrary.CS_RECT_SIZE_PREV}) {
            s.set(ValueLayout.JAVA_SHORT, off, (short) width);
            s.set(ValueLayout.JAVA_SHORT, off + 2, (short) height);
        }
        s.set(ValueLayout.JAVA_INT, NrdLibrary.CS_FRAME_INDEX, 0);
        s.set(ValueLayout.JAVA_BYTE, NrdLibrary.CS_ACCUMULATION_MODE,
                (byte) NrdLibrary.ACCUMULATION_CLEAR_AND_RESTART);
        lib.setCommonSettings(instance, s);
    }

    private static void writeIdentity(MemorySegment settings, int offset) {
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                settings.set(ValueLayout.JAVA_FLOAT, offset + (col * 4L + row) * 4L, row == col ? 1f : 0f);
            }
        }
    }

    private List<NrdLibrary.Dispatch> fetchDispatches() {
        identifiers.set(ValueLayout.JAVA_INT, 0, DENOISER_ID);
        identifiers.set(ValueLayout.JAVA_INT, 4, SIGMA_ID);
        int rc = lib.getComputeDispatches(instance, identifiers, 2, outDescs, outCount);
        if (rc != NrdLibrary.RESULT_SUCCESS) {
            throw new IllegalStateException("nrdGetComputeDispatches failed: " + rc);
        }
        return NrdLibrary.readDispatches(outDescs.get(ValueLayout.ADDRESS, 0),
                outCount.get(ValueLayout.JAVA_INT, 0));
    }

    // =================================================================================================
    // Vulkan setup
    // =================================================================================================

    private void createSamplers(VkDevice vk, MemoryStack stack) {
        VkSamplerCreateInfo sci = VkSamplerCreateInfo.calloc(stack).sType$Default()
                .magFilter(VK10.VK_FILTER_NEAREST).minFilter(VK10.VK_FILTER_NEAREST)
                .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .minLod(0f).maxLod(0f);
        LongBuffer pHandle = stack.mallocLong(1);
        check(VK10.vkCreateSampler(vk, sci, null, pHandle), "vkCreateSampler(NRD nearest)");
        nearestSampler = pHandle.get(0);
        RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SAMPLER, nearestSampler, "NRD nearest clamp sampler");
        sci.magFilter(VK10.VK_FILTER_LINEAR).minFilter(VK10.VK_FILTER_LINEAR);
        check(VK10.vkCreateSampler(vk, sci, null, pHandle), "vkCreateSampler(NRD linear)");
        linearSampler = pHandle.get(0);
        RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SAMPLER, linearSampler, "NRD linear clamp sampler");
    }

    private void createNrdLayout(VkDevice vk, MemoryStack stack, int samplerBindingBase) {
        LongBuffer pHandle = stack.mallocLong(1);
        // Set 0: partially-bound sampled + storage image ranges.
        int resourceBindings = perSetSampled + perSetStorage;
        VkDescriptorSetLayoutBinding.Buffer resBindings =
                VkDescriptorSetLayoutBinding.calloc(resourceBindings, stack);
        IntBuffer resFlags = stack.mallocInt(resourceBindings);
        int partiallyBound = 0x2; // VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT
        for (int i = 0; i < perSetSampled; i++) {
            resBindings.get(i).binding(sampledBase + i)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            resFlags.put(i, partiallyBound);
        }
        for (int j = 0; j < perSetStorage; j++) {
            int idx = perSetSampled + j;
            resBindings.get(idx).binding(storageBase + j)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            resFlags.put(idx, partiallyBound);
        }
        VkDescriptorSetLayoutBindingFlagsCreateInfo resBindingFlags =
                VkDescriptorSetLayoutBindingFlagsCreateInfo.calloc(stack).sType$Default()
                        .pBindingFlags(resFlags);
        VkDescriptorSetLayoutCreateInfo resLayoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                .sType$Default().pNext(resBindingFlags.address()).pBindings(resBindings);
        check(VK10.vkCreateDescriptorSetLayout(vk, resLayoutInfo, null, pHandle),
                "vkCreateDescriptorSetLayout(NRD resources)");
        resourceSetLayout = pHandle.get(0);
        RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET_LAYOUT, resourceSetLayout,
                "NRD resource descriptor set layout");

        // Set 1: two immutable samplers + dynamic uniform buffer.
        VkDescriptorSetLayoutBinding.Buffer cbBindings = VkDescriptorSetLayoutBinding.calloc(3, stack);
        cbBindings.get(0).binding(samplerBindingBase)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLER).descriptorCount(1)
                .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                .pImmutableSamplers(stack.longs(nearestSampler));
        cbBindings.get(1).binding(samplerBindingBase + 1)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLER).descriptorCount(1)
                .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                .pImmutableSamplers(stack.longs(linearSampler));
        cbBindings.get(2).binding(cbBinding)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC).descriptorCount(1)
                .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
        VkDescriptorSetLayoutCreateInfo cbLayoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                .sType$Default().pBindings(cbBindings);
        check(VK10.vkCreateDescriptorSetLayout(vk, cbLayoutInfo, null, pHandle),
                "vkCreateDescriptorSetLayout(NRD constants)");
        commonSetLayout = pHandle.get(0);
        RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET_LAYOUT, commonSetLayout,
                "NRD constants descriptor set layout");

        VkPipelineLayoutCreateInfo plci = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                .pSetLayouts(stack.longs(resourceSetLayout, commonSetLayout));
        check(VK10.vkCreatePipelineLayout(vk, plci, null, pHandle), "vkCreatePipelineLayout(NRD)");
        nrdLayout = pHandle.get(0);
        RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE_LAYOUT, nrdLayout, "NRD pipeline layout");
    }

    private void createNrdPipelines(VkDevice vk, MemoryStack stack) {
        String entry = desc.shaderEntryPoint();
        pipelines = new long[desc.pipelines().size()];
        for (int i = 0; i < pipelines.length; i++) {
            NrdLibrary.Pipeline p = desc.pipelines().get(i);
            pipelines[i] = createPipeline(stack, nrdLayout, p.spirvAddress(), p.spirvSize(), entry,
                    "NRD " + p.shaderName());
        }
    }

    private void createConstantBuffer(MemoryStack stack) {
        VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
        VK10.vkGetPhysicalDeviceProperties(ctx.vk().getPhysicalDevice(), props);
        long align = Math.max(256L, props.limits().minUniformBufferOffsetAlignment());
        cbStride = (cbMaxDataSize + align - 1) / align * align;
        if (cbStride > Integer.MAX_VALUE / (CB_SLOTS_PER_FRAME * CB_FRAME_RING)) {
            throw new IllegalStateException("NRD constant buffer stride too large: " + cbStride);
        }
        cbBuffer = ctx.createBuffer(cbStride * CB_SLOTS_PER_FRAME * CB_FRAME_RING,
                VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true, "NRD constants ring");
    }

    private void createPreparePass(VkDevice vk, MemoryStack stack) {
        int bindingCount = RtBindings.NRD_PREPARE_BINDING_COUNT;
        VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(bindingCount, stack);
        for (int i = 0; i < bindingCount; i++) {
            bindings.get(i).binding(i).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
        }
        VkDescriptorSetLayoutCreateInfo dslci = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                .sType$Default().pBindings(bindings);
        LongBuffer pHandle = stack.mallocLong(1);
        check(VK10.vkCreateDescriptorSetLayout(vk, dslci, null, pHandle),
                "vkCreateDescriptorSetLayout(NRD prepare)");
        long dsl = pHandle.get(0);
        VkPipelineLayoutCreateInfo plci = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                .pSetLayouts(stack.longs(dsl));
        check(VK10.vkCreatePipelineLayout(vk, plci, null, pHandle), "vkCreatePipelineLayout(NRD prepare)");
        prepareLayout = pHandle.get(0);
        preparePipeline = createPipelineFromResource(stack, prepareLayout, PREPARE_SHADER, "NRD prepare");
        preparePool = createSimplePool(ctx, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, bindingCount,
                "NRD prepare descriptor pool");
        prepareSet = allocateSimpleSet(vk, preparePool, dsl, stack, "NRD prepare descriptor set");
        writeStorageSet(vk, prepareSet, stack,
                new int[]{
                        RtBindings.NRD_PREPARE_DIFF_SIGNAL, RtBindings.NRD_PREPARE_SPEC_SIGNAL,
                        RtBindings.NRD_PREPARE_NORMAL, RtBindings.NRD_PREPARE_MOTION,
                        RtBindings.NRD_PREPARE_VIEWZ, RtBindings.NRD_PREPARE_MV,
                        RtBindings.NRD_PREPARE_NORMAL_ROUGH, RtBindings.NRD_PREPARE_ALBEDO
                },
                new long[]{
                        diffSignal.view, specSignal.view, gNormal.view, gMotion.view, viewZ.view,
                        nrdMv.view, nrdNormalRough.view, gAlbedo.view
                });
    }

    private void createCompositePass(VkDevice vk, MemoryStack stack) {
        int bindingCount = RtBindings.NRD_COMPOSITE_BINDING_COUNT;
        VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(bindingCount, stack);
        for (int i = 0; i < bindingCount; i++) {
            bindings.get(i).binding(i).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
        }
        VkDescriptorSetLayoutCreateInfo dslci = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                .sType$Default().pBindings(bindings);
        LongBuffer pHandle = stack.mallocLong(1);
        check(VK10.vkCreateDescriptorSetLayout(vk, dslci, null, pHandle),
                "vkCreateDescriptorSetLayout(NRD composite)");
        long dsl = pHandle.get(0);
        VkPushConstantRange.Buffer push = VkPushConstantRange.calloc(1, stack);
        push.get(0).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(4);
        VkPipelineLayoutCreateInfo plci = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                .pSetLayouts(stack.longs(dsl)).pPushConstantRanges(push);
        check(VK10.vkCreatePipelineLayout(vk, plci, null, pHandle), "vkCreatePipelineLayout(NRD composite)");
        compositeLayout = pHandle.get(0);
        compositePipeline = createPipelineFromResource(stack, compositeLayout, COMPOSITE_SHADER, "NRD composite");
        compositePool = createSimplePool(ctx, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, bindingCount,
                "NRD composite descriptor pool");
        compositeSet = allocateSimpleSet(vk, compositePool, dsl, stack, "NRD composite descriptor set");
        writeStorageSet(vk, compositeSet, stack,
                new int[]{
                        RtBindings.NRD_COMPOSITE_DENOISED_DIFF, RtBindings.NRD_COMPOSITE_DENOISED_SPEC,
                        RtBindings.NRD_COMPOSITE_TRACE_COLOR, RtBindings.NRD_COMPOSITE_VIEWZ,
                        RtBindings.NRD_COMPOSITE_ALBEDO, RtBindings.NRD_COMPOSITE_SHADOW_TERM,
                        RtBindings.NRD_COMPOSITE_SHADOW
                },
                new long[]{
                        denoisedDiff.view, denoisedSpec.view, traceColor.view, viewZ.view, gAlbedo.view,
                        shadowTerm.view, nrdShadow.view
                });
    }

    private void createDispatchSets(VkDevice vk, MemoryStack stack, List<NrdLibrary.Dispatch> dispatches) {
        int n = dispatches.size();
        VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(4, stack);
        sizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).descriptorCount(n * perSetSampled);
        sizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(n * perSetStorage);
        sizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC).descriptorCount(1);
        sizes.get(3).type(VK10.VK_DESCRIPTOR_TYPE_SAMPLER).descriptorCount(2);
        VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                .maxSets(n + 1).pPoolSizes(sizes);
        LongBuffer pPool = stack.mallocLong(1);
        check(VK10.vkCreateDescriptorPool(vk, poolInfo, null, pPool), "vkCreateDescriptorPool(NRD)");
        dispatchPool = pPool.get(0);
        RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_POOL, dispatchPool, "NRD descriptor pool");

        LongBuffer setLayouts = stack.mallocLong(n);
        for (int i = 0; i < n; i++) {
            setLayouts.put(i, resourceSetLayout);
        }
        VkDescriptorSetAllocateInfo dsai = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                .descriptorPool(dispatchPool).pSetLayouts(setLayouts);
        LongBuffer pSets = stack.mallocLong(n);
        check(VK10.vkAllocateDescriptorSets(vk, dsai, pSets), "vkAllocateDescriptorSets(NRD dispatch)");
        dispatchSets = new long[n];
        pSets.get(dispatchSets);

        VkDescriptorSetAllocateInfo commonInfo = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                .descriptorPool(dispatchPool).pSetLayouts(stack.longs(commonSetLayout));
        LongBuffer pCommon = stack.mallocLong(1);
        check(VK10.vkAllocateDescriptorSets(vk, commonInfo, pCommon),
                "vkAllocateDescriptorSets(NRD constants)");
        commonSet = pCommon.get(0);
        VkDescriptorBufferInfo.Buffer cbInfo = VkDescriptorBufferInfo.calloc(1, stack);
        cbInfo.get(0).buffer(cbBuffer.handle).offset(0).range(cbMaxDataSize);
        VkWriteDescriptorSet.Buffer cbWrite = VkWriteDescriptorSet.calloc(1, stack);
        cbWrite.get(0).sType$Default().dstSet(commonSet).dstBinding(cbBinding).descriptorCount(1)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC).pBufferInfo(cbInfo);
        VK10.vkUpdateDescriptorSets(vk, cbWrite, null);

        writeDispatchSetDescriptors(vk, stack, dispatches);
    }

    private void writeDispatchSetDescriptors(VkDevice vk, MemoryStack stack, List<NrdLibrary.Dispatch> dispatches) {
        for (int i = 0; i < dispatches.size(); i++) {
            NrdLibrary.Dispatch d = dispatches.get(i);
            List<NrdLibrary.DispatchResource> res = d.resources();
            int inputs = 0;
            for (NrdLibrary.DispatchResource r : res) {
                if (r.descriptorType() == NrdLibrary.DESCRIPTOR_TEXTURE) {
                    inputs++;
                }
            }
            int outputs = res.size() - inputs;
            VkDescriptorImageInfo.Buffer images = VkDescriptorImageInfo.calloc(Math.max(1, res.size()), stack);
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(2, stack);
            // Inputs (sampled) precede outputs (storage) in NRD's resource range order.
            for (int k = 0; k < inputs; k++) {
                images.get(k).imageView(viewFor(res.get(k))).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            }
            for (int k = 0; k < outputs; k++) {
                images.get(inputs + k).imageView(viewFor(res.get(inputs + k)))
                        .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            }
            int w = 0;
            if (inputs > 0) {
                writes.get(w).sType$Default().dstSet(dispatchSets[i]).dstBinding(sampledBase)
                        .descriptorCount(inputs).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                        .pImageInfo(VkDescriptorImageInfo.create(images.address(0), inputs));
                w++;
            }
            if (outputs > 0) {
                writes.get(w).sType$Default().dstSet(dispatchSets[i]).dstBinding(storageBase)
                        .descriptorCount(outputs).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .pImageInfo(VkDescriptorImageInfo.create(images.address(inputs), outputs));
                w++;
            }
            if (w > 0) {
                VK10.vkUpdateDescriptorSets(vk, VkWriteDescriptorSet.create(writes.address(), w), null);
            }
        }
    }

    private long viewFor(NrdLibrary.DispatchResource r) {
        switch (r.type()) {
            case NrdLibrary.RES_IN_MV:
                return nrdMv.view;
            case NrdLibrary.RES_IN_NORMAL_ROUGHNESS:
                return nrdNormalRough.view;
            case NrdLibrary.RES_IN_VIEWZ:
                return viewZ.view;
            case NrdLibrary.RES_IN_DIFF_RADIANCE_HITDIST:
                return diffSignal.view;
            case NrdLibrary.RES_IN_SPEC_RADIANCE_HITDIST:
                return specSignal.view;
            case NrdLibrary.RES_OUT_DIFF_RADIANCE_HITDIST:
                return denoisedDiff.view;
            case NrdLibrary.RES_OUT_SPEC_RADIANCE_HITDIST:
                return denoisedSpec.view;
            case NrdLibrary.RES_IN_PENUMBRA:
                return penumbra.view;
            case NrdLibrary.RES_OUT_SHADOW_TRANSLUCENCY:
                return nrdShadow.view;
            case NrdLibrary.RES_TRANSIENT_POOL:
                if (r.indexInPool() >= transientPool.length) {
                    throw new IllegalStateException("NRD transient pool index out of range: " + r.indexInPool());
                }
                return transientPool[r.indexInPool()].view;
            case NrdLibrary.RES_PERMANENT_POOL:
                if (r.indexInPool() >= permanentPool.length) {
                    throw new IllegalStateException("NRD permanent pool index out of range: " + r.indexInPool());
                }
                return permanentPool[r.indexInPool()].view;
            default:
                throw new IllegalStateException("Unsupported NRD dispatch resource type " + r.type());
        }
    }

    private static int[] signatureOf(List<NrdLibrary.Dispatch> dispatches) {
        int[] sig = new int[dispatches.size()];
        for (int i = 0; i < sig.length; i++) {
            sig[i] = dispatchHash(dispatches.get(i));
        }
        return sig;
    }

    private static int dispatchHash(NrdLibrary.Dispatch d) {
        int h = d.pipelineIndex();
        for (NrdLibrary.DispatchResource r : d.resources()) {
            h = 31 * h + (r.type() * 31 + r.indexInPool());
        }
        return h;
    }

    private static long createSimplePool(RtContext ctx, int descriptorType, int count, String label) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(1, stack);
            sizes.get(0).type(descriptorType).descriptorCount(count);
            VkDescriptorPoolCreateInfo dpci = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                    .maxSets(1).pPoolSizes(sizes);
            LongBuffer pPool = stack.mallocLong(1);
            check(VK10.vkCreateDescriptorPool(ctx.vk(), dpci, null, pPool), "vkCreateDescriptorPool(" + label + ")");
            long pool = pPool.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_POOL, pool, label);
            return pool;
        }
    }

    private static long allocateSimpleSet(VkDevice vk, long pool, long setLayout, MemoryStack stack, String label) {
        VkDescriptorSetAllocateInfo dsai = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                .descriptorPool(pool).pSetLayouts(stack.longs(setLayout));
        LongBuffer pSet = stack.mallocLong(1);
        check(VK10.vkAllocateDescriptorSets(vk, dsai, pSet), "vkAllocateDescriptorSets(" + label + ")");
        return pSet.get(0);
    }

    private static void writeStorageSet(VkDevice vk, long set, MemoryStack stack, int[] bindings, long[] views) {
        int n = bindings.length;
        VkDescriptorImageInfo.Buffer infos = VkDescriptorImageInfo.calloc(n, stack);
        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(n, stack);
        for (int i = 0; i < n; i++) {
            infos.get(i).imageView(views[i]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            writes.get(i).sType$Default().dstSet(set).dstBinding(bindings[i]).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(infos.address(i), 1));
        }
        VK10.vkUpdateDescriptorSets(vk, writes, null);
    }

    private long createPipeline(MemoryStack stack, long layout, long codeAddress, long codeSize,
                                String entry, String label) {
        VkDevice vk = ctx.vk();
        long nativeCode = MemoryUtil.nmemAllocChecked(codeSize);
        try {
            MemoryUtil.memCopy(codeAddress, nativeCode, codeSize);
            ByteBuffer code = MemoryUtil.memByteBuffer(nativeCode, (int) codeSize);
            VkShaderModuleCreateInfo smci = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code);
            LongBuffer pModule = stack.mallocLong(1);
            check(VK10.vkCreateShaderModule(vk, smci, null, pModule), "vkCreateShaderModule(" + label + ")");
            long module = pModule.get(0);
            try {
                VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack).sType$Default()
                        .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8(entry));
                VkComputePipelineCreateInfo.Buffer pci = VkComputePipelineCreateInfo.calloc(1, stack);
                pci.get(0).sType$Default().stage(stage).layout(layout);
                LongBuffer pPipeline = stack.mallocLong(1);
                check(VK10.vkCreateComputePipelines(vk, VK10.VK_NULL_HANDLE, pci, null, pPipeline),
                        "vkCreateComputePipelines(" + label + ")");
                long pipeline = pPipeline.get(0);
                RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE, pipeline, label);
                return pipeline;
            } finally {
                VK10.vkDestroyShaderModule(vk, module, null);
            }
        } finally {
            MemoryUtil.nmemFree(nativeCode);
        }
    }

    private long createPipelineFromResource(MemoryStack stack, long layout, String shader, String label) {
        byte[] bytes;
        try (InputStream in = RtNrd.class.getResourceAsStream(SHADER_DIR + shader)) {
            if (in == null) {
                throw new IllegalStateException("missing SPIR-V resource: " + SHADER_DIR + shader);
            }
            bytes = in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("failed to read SPIR-V resource: " + SHADER_DIR + shader, e);
        }
        long nativeCode = MemoryUtil.nmemAllocChecked(bytes.length);
        try {
            MemoryUtil.memByteBuffer(nativeCode, bytes.length).put(bytes);
            return createPipeline(stack, layout, nativeCode, bytes.length, "main", label);
        } finally {
            MemoryUtil.nmemFree(nativeCode);
        }
    }

    // =================================================================================================
    // Frame recording
    // =================================================================================================

    /** Dispatch the NRD input preparation pass (pack guides / raw signals into NRD's input formats). */
    public void prepare(VkCommandBuffer cmd) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, preparePipeline);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, prepareLayout, 0,
                    stack.longs(prepareSet), null);
            VK10.vkCmdDispatch(cmd, (width + THREAD_GROUP - 1) / THREAD_GROUP,
                    (height + THREAD_GROUP - 1) / THREAD_GROUP, 1);
        }
    }

    /**
     * Push this frame's CommonSettings into NRD and record its dispatches (barrier-separated).
     *
     * @param viewToClip  unjittered view→clip projection (as passed to the world trace)
     * @param worldToView rotation-only world→view matrix (camera at origin)
     * @param jitterXUv   current sub-pixel jitter X in UV units (jitterPixels / renderWidth)
     * @param jitterYUv   current sub-pixel jitter Y in UV units (jitterPixels / renderHeight)
     * @param camDeltaX   camera displacement this frame (current - previous) in world axes
     */
    public void denoise(VkCommandBuffer cmd, Matrix4fc viewToClip, Matrix4fc worldToView,
                        float jitterXUv, float jitterYUv, float camDeltaX, float camDeltaY, float camDeltaZ) {
        boolean reset = !historyValid;
        // NRD assumes a D3D-style uv->ndc mapping (v=0 is the top row and maps to ndc.y=+1 for a matrix
        // with positive m11). The world trace maps row 0 to ndc.y=-1, so hand NRD the clip-y-flipped
        // projection; its view-space reconstruction then matches the traced rays exactly.
        tmpViewToClip.scaling(1f, -1f, 1f).mul(viewToClip);
        if (reset) {
            tmpPrevViewToClip.set(tmpViewToClip);
            tmpWorldToViewPrev.set(worldToView);
        } else {
            tmpPrevViewToClip.scaling(1f, -1f, 1f).mul(prevViewToClip);
            // worldToViewPrev maps current camera-relative world points into the previous view:
            // R_prev * (X + deltaC) = R_prev * X + R_prev * deltaC.
            tmpWorldToViewPrev.set(prevWorldToView);
            float tx = prevWorldToView.get(0, 0) * camDeltaX + prevWorldToView.get(1, 0) * camDeltaY
                    + prevWorldToView.get(2, 0) * camDeltaZ;
            float ty = prevWorldToView.get(0, 1) * camDeltaX + prevWorldToView.get(1, 1) * camDeltaY
                    + prevWorldToView.get(2, 1) * camDeltaZ;
            float tz = prevWorldToView.get(0, 2) * camDeltaX + prevWorldToView.get(1, 2) * camDeltaY
                    + prevWorldToView.get(2, 2) * camDeltaZ;
            tmpWorldToViewPrev.setTranslation(tx, ty, tz);
        }

        MemorySegment s = commonSettings;
        writeMatrix(s, NrdLibrary.CS_VIEW_TO_CLIP, tmpViewToClip);
        writeMatrix(s, NrdLibrary.CS_VIEW_TO_CLIP_PREV, tmpPrevViewToClip);
        writeMatrix(s, NrdLibrary.CS_WORLD_TO_VIEW, worldToView);
        writeMatrix(s, NrdLibrary.CS_WORLD_TO_VIEW_PREV, tmpWorldToViewPrev);
        s.set(ValueLayout.JAVA_FLOAT, NrdLibrary.CS_MOTION_VECTOR_SCALE, 1f);
        s.set(ValueLayout.JAVA_FLOAT, NrdLibrary.CS_MOTION_VECTOR_SCALE + 4, 1f);
        s.set(ValueLayout.JAVA_FLOAT, NrdLibrary.CS_MOTION_VECTOR_SCALE + 8, 0f);
        s.set(ValueLayout.JAVA_FLOAT, NrdLibrary.CS_CAMERA_JITTER, jitterXUv);
        s.set(ValueLayout.JAVA_FLOAT, NrdLibrary.CS_CAMERA_JITTER + 4, jitterYUv);
        float prevJx = reset ? jitterXUv : lastJitterXUv;
        float prevJy = reset ? jitterYUv : lastJitterYUv;
        s.set(ValueLayout.JAVA_FLOAT, NrdLibrary.CS_CAMERA_JITTER_PREV, prevJx);
        s.set(ValueLayout.JAVA_FLOAT, NrdLibrary.CS_CAMERA_JITTER_PREV + 4, prevJy);
        lastJitterXUv = jitterXUv;
        lastJitterYUv = jitterYUv;
        for (int off : new int[]{NrdLibrary.CS_RESOURCE_SIZE, NrdLibrary.CS_RESOURCE_SIZE_PREV,
                NrdLibrary.CS_RECT_SIZE, NrdLibrary.CS_RECT_SIZE_PREV}) {
            s.set(ValueLayout.JAVA_SHORT, off, (short) width);
            s.set(ValueLayout.JAVA_SHORT, off + 2, (short) height);
        }
        s.set(ValueLayout.JAVA_FLOAT, NrdLibrary.CS_DENOISING_RANGE, DENOISING_RANGE);
        frameIndex = reset ? 0 : frameIndex + 1;
        s.set(ValueLayout.JAVA_INT, NrdLibrary.CS_FRAME_INDEX, frameIndex);
        s.set(ValueLayout.JAVA_BYTE, NrdLibrary.CS_ACCUMULATION_MODE,
                (byte) (reset ? NrdLibrary.ACCUMULATION_CLEAR_AND_RESTART : NrdLibrary.ACCUMULATION_CONTINUE));
        s.set(ValueLayout.JAVA_BYTE, NrdLibrary.CS_IS_MV_WORLD, (byte) 0);
        s.set(ValueLayout.JAVA_BYTE, NrdLibrary.CS_HISTORY_CONFIDENCE, (byte) 0);
        s.set(ValueLayout.JAVA_BYTE, NrdLibrary.CS_DISOCCLUSION_MIX, (byte) 0);
        s.set(ValueLayout.JAVA_BYTE, NrdLibrary.CS_VALIDATION, (byte) 0);
        lib.setCommonSettings(instance, s);

        prevViewToClip.set(viewToClip);
        prevWorldToView.set(worldToView);
        historyValid = true;

        List<NrdLibrary.Dispatch> dispatches = fetchDispatches();
        if (!Arrays.equals(dispatchSignature, signatureOf(dispatches))) {
            rebuildDispatchSets(dispatches);
        }

        long frameBase = (long) cbFrameRing * cbStride * CB_SLOTS_PER_FRAME;
        cbFrameRing = (cbFrameRing + 1) % CB_FRAME_RING;
        long currentCbOffset = -1L;
        int usedSlots = 0;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            for (int i = 0; i < dispatches.size(); i++) {
                NrdLibrary.Dispatch d = dispatches.get(i);
                if (d.constantBufferSize() > 0 && (!d.constantsMatchPrevious() || currentCbOffset < 0L)) {
                    if (usedSlots >= CB_SLOTS_PER_FRAME) {
                        throw new IllegalStateException("NRD exceeded " + CB_SLOTS_PER_FRAME
                                + " constant blocks in one frame");
                    }
                    long offset = frameBase + (long) usedSlots * cbStride;
                    usedSlots++;
                    MemoryUtil.memCopy(d.constantBufferAddress(), cbBuffer.mapped + offset, d.constantBufferSize());
                    currentCbOffset = offset;
                }
                int dynamicOffset = (int) (currentCbOffset >= 0L ? currentCbOffset : 0L);
                VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipelines[d.pipelineIndex()]);
                VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, nrdLayout, 0,
                        stack.longs(dispatchSets[i], commonSet), stack.ints(dynamicOffset));
                VK10.vkCmdDispatch(cmd, d.gridWidth(), d.gridHeight(), 1);
                VulkanCommandEncoder.memoryBarrier(cmd, stack);
            }
        }
        if (usedSlots > 0) {
            cbBuffer.flush(frameBase, (long) usedSlots * cbStride);
        }
    }

    /** Dispatch the NRD composite pass: unpack REBLUR outputs into the trace color buffer. */
    public void composite(VkCommandBuffer cmd, float denoisingRange) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, compositePipeline);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, compositeLayout, 0,
                    stack.longs(compositeSet), null);
            ByteBuffer push = stack.malloc(4);
            push.putFloat(0, denoisingRange);
            VK10.vkCmdPushConstants(cmd, compositeLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
            VK10.vkCmdDispatch(cmd, (width + THREAD_GROUP - 1) / THREAD_GROUP,
                    (height + THREAD_GROUP - 1) / THREAD_GROUP, 1);
        }
    }

    private void rebuildDispatchSets(List<NrdLibrary.Dispatch> dispatches) {
        // The settings never change for a live instance; this is only a safety net for library-internal
        // permutation changes. Recreate the whole pool with an idle device.
        ctx.waitIdle();
        VkDevice vk = ctx.vk();
        long oldPool = dispatchPool;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int n = dispatches.size();
            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(4, stack);
            sizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).descriptorCount(n * perSetSampled);
            sizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(n * perSetStorage);
            sizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC).descriptorCount(1);
            sizes.get(3).type(VK10.VK_DESCRIPTOR_TYPE_SAMPLER).descriptorCount(2);
            VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                    .maxSets(n + 1).pPoolSizes(sizes);
            LongBuffer pPool = stack.mallocLong(1);
            check(VK10.vkCreateDescriptorPool(vk, poolInfo, null, pPool), "vkCreateDescriptorPool(NRD rebuild)");
            long pool = pPool.get(0);
            LongBuffer setLayouts = stack.mallocLong(n);
            for (int i = 0; i < n; i++) {
                setLayouts.put(i, resourceSetLayout);
            }
            VkDescriptorSetAllocateInfo dsai = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                    .descriptorPool(pool).pSetLayouts(setLayouts);
            LongBuffer pSets = stack.mallocLong(n);
            check(VK10.vkAllocateDescriptorSets(vk, dsai, pSets), "vkAllocateDescriptorSets(NRD rebuild)");
            long[] sets = new long[n];
            pSets.get(sets);
            VkDescriptorSetAllocateInfo commonInfo = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                    .descriptorPool(pool).pSetLayouts(stack.longs(commonSetLayout));
            LongBuffer pCommon = stack.mallocLong(1);
            check(VK10.vkAllocateDescriptorSets(vk, commonInfo, pCommon),
                    "vkAllocateDescriptorSets(NRD constants rebuild)");
            long newCommon = pCommon.get(0);
            VkDescriptorBufferInfo.Buffer cbInfo = VkDescriptorBufferInfo.calloc(1, stack);
            cbInfo.get(0).buffer(cbBuffer.handle).offset(0).range(cbMaxDataSize);
            VkWriteDescriptorSet.Buffer cbWrite = VkWriteDescriptorSet.calloc(1, stack);
            cbWrite.get(0).sType$Default().dstSet(newCommon).dstBinding(cbBinding).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC).pBufferInfo(cbInfo);
            VK10.vkUpdateDescriptorSets(vk, cbWrite, null);
            long[] oldSets = dispatchSets;
            long oldCommon = commonSet;
            dispatchSets = sets;
            commonSet = newCommon;
            try {
                writeDispatchSetDescriptors(vk, stack, dispatches);
            } catch (Throwable t) {
                dispatchSets = oldSets;
                commonSet = oldCommon;
                VK10.vkDestroyDescriptorPool(vk, pool, null);
                throw t;
            }
            dispatchPool = pool;
            dispatchSignature = signatureOf(dispatches);
            if (oldPool != 0L) {
                VK10.vkDestroyDescriptorPool(vk, oldPool, null);
            }
        }
    }

    private static void writeMatrix(MemorySegment settings, int offset, Matrix4fc m) {
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                settings.set(ValueLayout.JAVA_FLOAT, offset + (col * 4L + row) * 4L, m.get(col, row));
            }
        }
    }

    // =================================================================================================
    // Shared library loading
    // =================================================================================================

    private static synchronized NrdLibrary sharedLibrary() {
        if (sharedLibrary != null) {
            return sharedLibrary;
        }
        if (libraryUnavailable) {
            throw new IllegalStateException("NRD runtime library unavailable");
        }
        try {
            Path path = resolveLibraryPath();
            NrdLibrary lib = NrdLibrary.load(path);
            CausticaMod.LOGGER.info("NRD {} loaded from {}", NrdLibrary.version(lib.libraryDesc()), path);
            sharedLibrary = lib;
            return lib;
        } catch (Throwable t) {
            libraryUnavailable = true;
            CausticaMod.LOGGER.warn("NRD runtime unavailable; DLSS-SR path will feed the raw trace", t);
            throw new IllegalStateException("NRD runtime unavailable", t);
        }
    }

    private static Path resolveLibraryPath() throws IOException {
        String override = System.getProperty("caustica.nrd.path");
        if (override == null || override.isBlank()) {
            override = System.getenv("CAUSTICA_NRD_PATH");
        }
        String os = System.getProperty("os.name", "").toLowerCase();
        String arch = System.getProperty("os.arch", "").toLowerCase();
        boolean x64 = arch.equals("x86_64") || arch.equals("amd64");
        String platformDir;
        String libName;
        if (os.contains("win") && x64) {
            platformDir = "windows-x64";
            libName = "NRD.dll";
        } else if (os.contains("linux") && x64) {
            platformDir = "linux-x64";
            libName = "libNRD.so";
        } else {
            throw new IllegalStateException("NRD is not supported on " + os + "/" + arch);
        }
        if (override != null && !override.isBlank()) {
            Path p = Path.of(override);
            if (Files.isDirectory(p)) {
                p = p.resolve(libName);
            }
            if (Files.isRegularFile(p)) {
                return p;
            }
            throw new IllegalStateException("NRD library override not found: " + p);
        }
        String resource = "/caustica/natives/" + platformDir + "/" + libName;
        try (InputStream in = RtNrd.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("bundled NRD library missing from resources: " + resource);
            }
            byte[] bytes = in.readAllBytes();
            Path dir = FabricLoader.getInstance().getGameDir().resolve("caustica-nrd");
            Files.createDirectories(dir);
            Path dst = dir.resolve(libName);
            if (!Files.isRegularFile(dst) || Files.size(dst) != bytes.length
                    || !Arrays.equals(Files.readAllBytes(dst), bytes)) {
                Files.write(dst, bytes);
            }
            return dst;
        }
    }

    // =================================================================================================
    // Teardown
    // =================================================================================================

    /** Destroy all native/Vulkan objects created so far; safe on a partially initialized instance. */
    private void releaseNative() {
        VkDevice vk = ctx.vk();
        for (long p : pipelines) {
            if (p != 0L) {
                VK10.vkDestroyPipeline(vk, p, null);
            }
        }
        if (preparePipeline != 0L) {
            VK10.vkDestroyPipeline(vk, preparePipeline, null);
        }
        if (compositePipeline != 0L) {
            VK10.vkDestroyPipeline(vk, compositePipeline, null);
        }
        if (prepareLayout != 0L) {
            VK10.vkDestroyPipelineLayout(vk, prepareLayout, null);
        }
        if (compositeLayout != 0L) {
            VK10.vkDestroyPipelineLayout(vk, compositeLayout, null);
        }
        if (nrdLayout != 0L) {
            VK10.vkDestroyPipelineLayout(vk, nrdLayout, null);
        }
        if (dispatchPool != 0L) {
            VK10.vkDestroyDescriptorPool(vk, dispatchPool, null);
        }
        if (preparePool != 0L) {
            VK10.vkDestroyDescriptorPool(vk, preparePool, null);
        }
        if (compositePool != 0L) {
            VK10.vkDestroyDescriptorPool(vk, compositePool, null);
        }
        if (resourceSetLayout != 0L) {
            VK10.vkDestroyDescriptorSetLayout(vk, resourceSetLayout, null);
        }
        if (commonSetLayout != 0L) {
            VK10.vkDestroyDescriptorSetLayout(vk, commonSetLayout, null);
        }
        if (nearestSampler != 0L) {
            VK10.vkDestroySampler(vk, nearestSampler, null);
        }
        if (linearSampler != 0L) {
            VK10.vkDestroySampler(vk, linearSampler, null);
        }
        if (cbBuffer != null) {
            cbBuffer.destroy();
            cbBuffer = null;
        }
        destroyOwnedImages();
        if (instance != null && lib != null) {
            try {
                lib.destroyInstance(instance);
            } catch (Throwable t) {
                CausticaMod.LOGGER.warn("NRD destroyInstance failed", t);
            }
            instance = null;
        }
        if (arena != null) {
            arena.close();
            arena = null;
        }
        pipelines = new long[0];
        dispatchSets = new long[0];
        permanentPool = new RtImage[0];
        transientPool = new RtImage[0];
        nrdMv = null;
        nrdNormalRough = null;
        denoisedDiff = null;
        denoisedSpec = null;
        nrdShadow = null;
        prepareLayout = preparePipeline = preparePool = 0L;
        compositeLayout = compositePipeline = compositePool = 0L;
        nrdLayout = resourceSetLayout = commonSetLayout = 0L;
        nearestSampler = linearSampler = 0L;
        dispatchPool = 0L;
        commonSet = 0L;
    }

    private void destroyOwnedImages() {
        if (nrdMv != null) {
            nrdMv.destroy();
        }
        if (nrdNormalRough != null) {
            nrdNormalRough.destroy();
        }
        if (denoisedDiff != null) {
            denoisedDiff.destroy();
        }
        if (denoisedSpec != null) {
            denoisedSpec.destroy();
        }
        if (nrdShadow != null) {
            nrdShadow.destroy();
        }
        for (RtImage img : permanentPool) {
            if (img != null) {
                img.destroy();
            }
        }
        for (RtImage img : transientPool) {
            if (img != null) {
                img.destroy();
            }
        }
    }

    public void destroy() {
        if (destroyed) {
            return;
        }
        destroyed = true;
        ctx.waitIdle();
        releaseNative();
    }
}
