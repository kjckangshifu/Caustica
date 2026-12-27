package dev.comfyfluffy.caustica.rt.pipeline;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.numos.NumosRuntime;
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
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static dev.comfyfluffy.caustica.rt.RtContext.check;

/**
 * Caustica-side bridge to NUMOS: resamples the linear view-Z guide to display resolution and runs
 * the NUMOS host composite shader (sky miss replacement + screen-space cloud composite). NUMOS's
 * own backend records its passes into the same command buffer through {@link NumosRuntime}.
 */
public final class RtNumosBridge {
    private static final String SHADER_DIR = "/caustica/shaders/numos_bridge/";
    private static final int RING = 4;
    private static final int CLOUD_SHADOW_SIZE = 256;

    private static final int B_SCENE = 0;
    private static final int B_VIEW_Z = 1;
    private static final int B_OUTPUT = 2;
    private static final int B_CAMERA = 3;
    private static final int B_ARGS = 4;
    private static final int B_PARAMS = 5;
    private static final int B_TRANS = 6;
    private static final int B_MULTI = 7;
    private static final int B_SKY_VIEW = 8;
    private static final int B_SKY_SAMPLER = 9;
    private static final int B_CLOUD_SKY = 10;
    private static final int B_CLOUD_SHADOW = 11;
    private static final int B_CLOUD_NOISE_SAMPLER = 12;
    private static final int B_CLOUD_SECONDARY = 13;
    private static final int B_NIGHT_CELLS = 15;
    private static final int B_NIGHT_STARS = 16;
    private static final int B_NIGHT_MW = 17;
    private static final int B_NIGHT_STARLOW = 18;
    private static final int B_NIGHT_MOON = 19;
    private static final int B_AP_FAR = 22;
    private static final int B_AP_FAR_T = 23;
    private static final int B_AP_SAMPLER = 27;
    private static final int B_CLOUD_RENDER = 28;
    private static final int B_CLOUD_DEPTH = 29;

    private static final int[] SAMPLED_BINDINGS = {
            B_SCENE, B_VIEW_Z, B_TRANS, B_MULTI, B_SKY_VIEW, B_CLOUD_SKY, B_CLOUD_SHADOW, B_CLOUD_SECONDARY,
            B_NIGHT_STARLOW, B_NIGHT_MOON, B_AP_FAR, B_AP_FAR_T, B_CLOUD_RENDER, B_CLOUD_DEPTH};
    private static final int[] SAMPLER_BINDINGS = {B_SKY_SAMPLER, B_CLOUD_NOISE_SAMPLER, B_AP_SAMPLER};
    private static final int[] UNIFORM_BINDINGS = {B_CAMERA, B_ARGS, B_PARAMS};
    private static final int[] STORAGE_BUFFER_BINDINGS = {B_NIGHT_CELLS, B_NIGHT_STARS, B_NIGHT_MW};

    private final RtContext ctx;
    private final int width;
    private final int height;
    private final long dsl;
    private final long layout;
    private final long pipeline;
    private final long pool;
    private final long[] sets = new long[RING];
    private final long depthDsl;
    private final long depthLayout;
    private final long depthPipeline;
    private final long depthPool;
    private final long[] depthSets = new long[RING];
    private final long shadowDsl;
    private final long shadowLayout;
    private final long shadowPipeline;
    private final long shadowPool;
    private final long[] shadowSets = new long[RING];
    private final long skyViewSampler;
    private final long cloudNoiseSampler;
    private final long linearClampSampler;
    private final RtBuffer dummyBuffer;
    private final RtBuffer[] cameraBuf = new RtBuffer[RING];
    private final RtBuffer[] argsBuf = new RtBuffer[RING];
    private final RtBuffer[] paramsBuf = new RtBuffer[RING];
    private final RtBuffer[] depthParamsBuf = new RtBuffer[RING];
    private final RtBuffer[] shadowArgsBuf = new RtBuffer[RING];
    private final RtBuffer[] shadowParamsBuf = new RtBuffer[RING];
    private final RtImage linearViewZ;
    private long boundSignature = Long.MIN_VALUE;
    private long boundDummyView;
    private int ring;
    private int shadowRing;
    private boolean destroyed;

    public RtNumosBridge(RtContext ctx, int width, int height, long dsl, long layout, long pipeline, long pool,
                         long[] sets, long depthDsl, long depthLayout, long depthPipeline, long depthPool,
                         long[] depthSets, long shadowDsl, long shadowLayout, long shadowPipeline, long shadowPool,
                         long[] shadowSets, long skyViewSampler, long cloudNoiseSampler, long linearClampSampler,
                         RtBuffer dummyBuffer) {
        this.ctx = ctx;
        this.width = width;
        this.height = height;
        this.dsl = dsl;
        this.layout = layout;
        this.pipeline = pipeline;
        this.pool = pool;
        System.arraycopy(sets, 0, this.sets, 0, RING);
        this.depthDsl = depthDsl;
        this.depthLayout = depthLayout;
        this.depthPipeline = depthPipeline;
        this.depthPool = depthPool;
        System.arraycopy(depthSets, 0, this.depthSets, 0, RING);
        this.shadowDsl = shadowDsl;
        this.shadowLayout = shadowLayout;
        this.shadowPipeline = shadowPipeline;
        this.shadowPool = shadowPool;
        System.arraycopy(shadowSets, 0, this.shadowSets, 0, RING);
        this.skyViewSampler = skyViewSampler;
        this.cloudNoiseSampler = cloudNoiseSampler;
        this.linearClampSampler = linearClampSampler;
        this.dummyBuffer = dummyBuffer;
        this.linearViewZ = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R32_SFLOAT,
                "NUMOS linear view Z " + width + "x" + height);
        for (int i = 0; i < RING; i++) {
            cameraBuf[i] = ctx.createBuffer(4096L, VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true, "numos camera");
            argsBuf[i] = ctx.createBuffer(8192L, VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true, "numos args");
            paramsBuf[i] = ctx.createBuffer(32L, VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true, "numos params");
            depthParamsBuf[i] = ctx.createBuffer(16L, VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true, "numos depth params");
            shadowArgsBuf[i] = ctx.createBuffer(8192L, VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true, "numos shadow args");
            shadowParamsBuf[i] = ctx.createBuffer(32L, VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true, "numos shadow params");
        }
    }

    public static RtNumosBridge create(RtContext ctx, int width, int height) {
        VkDevice vk = ctx.vk();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer p = stack.mallocLong(1);
            // Composite descriptor set layout: only the bindings the compiled shader declares.
            int count = SAMPLED_BINDINGS.length + SAMPLER_BINDINGS.length + UNIFORM_BINDINGS.length
                    + STORAGE_BUFFER_BINDINGS.length + 1;
            VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(count, stack);
            int i = 0;
            for (int binding : SAMPLED_BINDINGS) {
                b.get(i++).binding(binding).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            for (int binding : SAMPLER_BINDINGS) {
                b.get(i++).binding(binding).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLER)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            for (int binding : UNIFORM_BINDINGS) {
                b.get(i++).binding(binding).descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            for (int binding : STORAGE_BUFFER_BINDINGS) {
                b.get(i++).binding(binding).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            b.get(i).binding(B_OUTPUT).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            VkDescriptorSetLayoutCreateInfo dslci = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType$Default().pBindings(b);
            check(VK10.vkCreateDescriptorSetLayout(vk, dslci, null, p), "vkCreateDescriptorSetLayout(numos bridge)");
            long dsl = p.get(0);

            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(5, stack);
            sizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).descriptorCount(SAMPLED_BINDINGS.length * RING);
            sizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_SAMPLER).descriptorCount(SAMPLER_BINDINGS.length * RING);
            sizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(UNIFORM_BINDINGS.length * RING);
            sizes.get(3).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(STORAGE_BUFFER_BINDINGS.length * RING);
            sizes.get(4).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(RING);
            VkDescriptorPoolCreateInfo dpci = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                    .maxSets(RING).pPoolSizes(sizes);
            check(VK10.vkCreateDescriptorPool(vk, dpci, null, p), "vkCreateDescriptorPool(numos bridge)");
            long pool = p.get(0);

            VkDescriptorSetAllocateInfo dsai = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                    .descriptorPool(pool).pSetLayouts(stack.longs(dsl, dsl, dsl, dsl));
            LongBuffer pSets = stack.mallocLong(RING);
            check(VK10.vkAllocateDescriptorSets(vk, dsai, pSets), "vkAllocateDescriptorSets(numos bridge)");
            long[] sets = {pSets.get(0), pSets.get(1), pSets.get(2), pSets.get(3)};

            VkPipelineLayoutCreateInfo plci = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(dsl));
            check(VK10.vkCreatePipelineLayout(vk, plci, null, p), "vkCreatePipelineLayout(numos bridge)");
            long layout = p.get(0);
            long pipeline = createPipeline(vk, stack, layout, "main.comp.spv");

            // Depth resample pipeline: binding 0 sampled view-z, binding 1 storage out, binding 2 params UBO.
            VkDescriptorSetLayoutBinding.Buffer db = VkDescriptorSetLayoutBinding.calloc(3, stack);
            db.get(0).binding(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            db.get(1).binding(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            db.get(2).binding(2).descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            VkDescriptorSetLayoutCreateInfo ddsl = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType$Default().pBindings(db);
            check(VK10.vkCreateDescriptorSetLayout(vk, ddsl, null, p), "vkCreateDescriptorSetLayout(numos depth)");
            long depthDsl = p.get(0);

            VkDescriptorPoolSize.Buffer dSizes = VkDescriptorPoolSize.calloc(3, stack);
            dSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).descriptorCount(RING);
            dSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(RING);
            dSizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(RING);
            VkDescriptorPoolCreateInfo ddpci = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                    .maxSets(RING).pPoolSizes(dSizes);
            check(VK10.vkCreateDescriptorPool(vk, ddpci, null, p), "vkCreateDescriptorPool(numos depth)");
            long depthPool = p.get(0);

            VkDescriptorSetAllocateInfo ddsai = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                    .descriptorPool(depthPool).pSetLayouts(stack.longs(depthDsl, depthDsl, depthDsl, depthDsl));
            LongBuffer pDSets = stack.mallocLong(RING);
            check(VK10.vkAllocateDescriptorSets(vk, ddsai, pDSets), "vkAllocateDescriptorSets(numos depth)");
            long[] depthSets = {pDSets.get(0), pDSets.get(1), pDSets.get(2), pDSets.get(3)};

            VkPipelineLayoutCreateInfo dplci = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(depthDsl));
            check(VK10.vkCreatePipelineLayout(vk, dplci, null, p), "vkCreatePipelineLayout(numos depth)");
            long depthLayout = p.get(0);
            long depthPipeline = createPipeline(vk, stack, depthLayout, "depth.comp.spv");

            // Cloud shadow projection: args UBO, params UBO, cloud shadow map, sampler, output R16F map.
            VkDescriptorSetLayoutBinding.Buffer sb = VkDescriptorSetLayoutBinding.calloc(5, stack);
            sb.get(0).binding(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            sb.get(1).binding(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            sb.get(2).binding(2).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            sb.get(3).binding(3).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            sb.get(4).binding(4).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            VkDescriptorSetLayoutCreateInfo sdsl = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType$Default().pBindings(sb);
            check(VK10.vkCreateDescriptorSetLayout(vk, sdsl, null, p), "vkCreateDescriptorSetLayout(numos shadow)");
            long shadowDsl = p.get(0);

            VkDescriptorPoolSize.Buffer sSizes = VkDescriptorPoolSize.calloc(4, stack);
            sSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(2 * RING);
            sSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).descriptorCount(RING);
            sSizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_SAMPLER).descriptorCount(RING);
            sSizes.get(3).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(RING);
            VkDescriptorPoolCreateInfo sdpci = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                    .maxSets(RING).pPoolSizes(sSizes);
            check(VK10.vkCreateDescriptorPool(vk, sdpci, null, p), "vkCreateDescriptorPool(numos shadow)");
            long shadowPool = p.get(0);

            VkDescriptorSetAllocateInfo sdsai = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                    .descriptorPool(shadowPool).pSetLayouts(stack.longs(shadowDsl, shadowDsl, shadowDsl, shadowDsl));
            LongBuffer pSSets = stack.mallocLong(RING);
            check(VK10.vkAllocateDescriptorSets(vk, sdsai, pSSets), "vkAllocateDescriptorSets(numos shadow)");
            long[] shadowSets = {pSSets.get(0), pSSets.get(1), pSSets.get(2), pSSets.get(3)};

            VkPipelineLayoutCreateInfo splci = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(shadowDsl));
            check(VK10.vkCreatePipelineLayout(vk, splci, null, p), "vkCreatePipelineLayout(numos shadow)");
            long shadowLayout = p.get(0);
            long shadowPipeline = createPipeline(vk, stack, shadowLayout, "cloud_shadow.comp.spv");

            long skySampler = createSampler(vk, stack, VK10.VK_FILTER_LINEAR, VK10.VK_FILTER_LINEAR,
                    VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE, false, 0f);
            long noiseSampler = createSampler(vk, stack, VK10.VK_FILTER_LINEAR, VK10.VK_FILTER_LINEAR,
                    VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT, true, 16f);
            RtBuffer dummy = ctx.createBuffer(256L, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, "numos dummy ssbo");
            return new RtNumosBridge(ctx, width, height, dsl, layout, pipeline, pool, sets,
                    depthDsl, depthLayout, depthPipeline, depthPool, depthSets,
                    shadowDsl, shadowLayout, shadowPipeline, shadowPool, shadowSets,
                    skySampler, noiseSampler, skySampler, dummy);
        }
    }

    private static long createPipeline(VkDevice vk, MemoryStack stack, long layout, String shader) {
        long module = loadModule(vk, stack, shader);
        VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack).sType$Default()
                .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
        VkComputePipelineCreateInfo.Buffer cpci = VkComputePipelineCreateInfo.calloc(1, stack);
        cpci.get(0).sType$Default().stage(stage).layout(layout);
        LongBuffer p = stack.mallocLong(1);
        check(VK10.vkCreateComputePipelines(vk, VK10.VK_NULL_HANDLE, cpci, null, p),
                "vkCreateComputePipelines(numos " + shader + ")");
        VK10.vkDestroyShaderModule(vk, module, null);
        return p.get(0);
    }

    private static long createSampler(VkDevice vk, MemoryStack stack, int minFilter, int magFilter, int addressMode,
                                      boolean mipmap, float maxLod) {
        VkSamplerCreateInfo ci = VkSamplerCreateInfo.calloc(stack).sType$Default()
                .magFilter(magFilter).minFilter(minFilter).addressModeU(addressMode).addressModeV(addressMode)
                .addressModeW(addressMode).maxAnisotropy(1f).unnormalizedCoordinates(false)
                .mipmapMode(mipmap ? VK10.VK_SAMPLER_MIPMAP_MODE_LINEAR : VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                .minLod(0f).maxLod(mipmap ? maxLod : 0f);
        LongBuffer p = stack.mallocLong(1);
        check(VK10.vkCreateSampler(vk, ci, null, p), "vkCreateSampler(numos)");
        return p.get(0);
    }

    private static long loadModule(VkDevice vk, MemoryStack stack, String name) {
        byte[] bytes;
        try (InputStream in = RtNumosBridge.class.getResourceAsStream(SHADER_DIR + name)) {
            if (in == null) {
                throw new IllegalStateException("missing SPIR-V resource: " + SHADER_DIR + name);
            }
            bytes = in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("failed to read SPIR-V resource: " + SHADER_DIR + name, e);
        }
        ByteBuffer code = MemoryUtil.memAlloc(bytes.length).put(bytes);
        code.flip();
        try {
            VkShaderModuleCreateInfo smci = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code);
            LongBuffer p = stack.mallocLong(1);
            check(VK10.vkCreateShaderModule(vk, smci, null, p), "vkCreateShaderModule(" + name + ")");
            return p.get(0);
        } finally {
            MemoryUtil.memFree(code);
        }
    }

    private static final int[] ALL_BINDINGS = {
            0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 15, 16, 17, 18, 19, 22, 23, 27, 28, 29};

    private static int descriptorType(int binding) {
        if (binding == B_OUTPUT) {
            return VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
        }
        if (binding == B_CAMERA || binding == B_ARGS || binding == B_PARAMS) {
            return VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
        }
        if (binding == B_NIGHT_CELLS || binding == B_NIGHT_STARS || binding == B_NIGHT_MW) {
            return VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        }
        if (binding == B_SKY_SAMPLER || binding == B_CLOUD_NOISE_SAMPLER || binding == B_AP_SAMPLER) {
            return VK10.VK_DESCRIPTOR_TYPE_SAMPLER;
        }
        return VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE;
    }

    private long imageViewFor(int binding, long sceneView, long outputView, NumosRuntime rt) {
        return switch (binding) {
            case B_SCENE -> sceneView;
            case B_VIEW_Z -> linearViewZ.view;
            case B_OUTPUT -> outputView;
            case B_TRANS -> rt.transmittanceLutView;
            case B_MULTI -> rt.multiscatteringLutView;
            case B_SKY_VIEW -> rt.skyViewLutView;
            case B_CLOUD_SKY -> rt.cloudSkyTransmittanceLutView;
            case B_CLOUD_SHADOW -> rt.cloudShadowMapView;
            case B_CLOUD_SECONDARY -> rt.cloudSecondaryLutView;
            case B_NIGHT_STARLOW -> rt.nightStarlightLowView != 0L ? rt.nightStarlightLowView : rt.skyViewLutView;
            case B_NIGHT_MOON -> rt.nightMoonView != 0L ? rt.nightMoonView : rt.skyViewLutView;
            case B_AP_FAR -> rt.apFarScatterView != 0L ? rt.apFarScatterView : rt.cloudShadowMapView;
            case B_AP_FAR_T -> rt.apFarTransmittanceView != 0L ? rt.apFarTransmittanceView : rt.cloudShadowMapView;
            case B_CLOUD_RENDER -> rt.cloudRenderView != 0L ? rt.cloudRenderView : rt.skyViewLutView;
            case B_CLOUD_DEPTH -> rt.cloudDepthView != 0L ? rt.cloudDepthView : rt.skyViewLutView;
            default -> rt.skyViewLutView;
        };
    }

    private long samplerFor(int binding) {
        return switch (binding) {
            case B_SKY_SAMPLER -> skyViewSampler;
            case B_CLOUD_NOISE_SAMPLER -> cloudNoiseSampler;
            default -> linearClampSampler;
        };
    }

    private long bufferFor(int binding, int slot) {
        return switch (binding) {
            case B_CAMERA -> cameraBuf[slot].handle;
            case B_ARGS -> argsBuf[slot].handle;
            case B_PARAMS -> paramsBuf[slot].handle;
            case B_NIGHT_CELLS -> numosStarCells != 0L ? numosStarCells : dummyBuffer.handle;
            case B_NIGHT_STARS -> numosStars != 0L ? numosStars : dummyBuffer.handle;
            default -> numosMilkyWay != 0L ? numosMilkyWay : dummyBuffer.handle;
        };
    }

    private long numosStarCells;
    private long numosStars;
    private long numosMilkyWay;

    private void writeBridgeSet(int slot, long sceneView, long outputView, NumosRuntime rt) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int n = ALL_BINDINGS.length;
            VkDescriptorImageInfo.Buffer img = VkDescriptorImageInfo.calloc(n, stack);
            VkDescriptorBufferInfo.Buffer buf = VkDescriptorBufferInfo.calloc(n, stack);
            VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(n, stack);
            int k = 0;
            for (int binding : ALL_BINDINGS) {
                int type = descriptorType(binding);
                VkWriteDescriptorSet ws = w.get(k);
                ws.sType$Default().dstSet(sets[slot]).dstBinding(binding).dstArrayElement(0)
                        .descriptorCount(1).descriptorType(type);
                if (type == VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER || type == VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER) {
                    VkDescriptorBufferInfo bi = buf.get(k);
                    bi.buffer(bufferFor(binding, slot)).offset(0L)
                            .range(type == VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER ? VK10.VK_WHOLE_SIZE
                                    : (binding == B_CAMERA ? 4096L : binding == B_ARGS ? 8192L : 32L));
                    ws.pBufferInfo(buf.slice(k, 1));
                } else {
                    VkDescriptorImageInfo info = img.get(k);
                    info.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    if (type == VK10.VK_DESCRIPTOR_TYPE_SAMPLER) {
                        info.sampler(samplerFor(binding));
                    } else {
                        info.imageView(imageViewFor(binding, sceneView, outputView, rt));
                    }
                    ws.pImageInfo(img.slice(k, 1));
                }
                k++;
            }
            VK10.vkUpdateDescriptorSets(ctx.vk(), w, null);
        }
    }

    public long linearViewZImage() {
        return linearViewZ.image;
    }

    public long linearViewZView() {
        return linearViewZ.view;
    }

    private void writeDepthDescriptors(int slot, long srcViewZView) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer img = VkDescriptorImageInfo.calloc(2, stack);
            img.get(0).imageView(srcViewZView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            img.get(1).imageView(linearViewZ.view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            VkDescriptorBufferInfo.Buffer buf = VkDescriptorBufferInfo.calloc(1, stack);
            buf.get(0).buffer(depthParamsBuf[slot].handle).offset(0L).range(16L);
            VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(3, stack);
            w.get(0).sType$Default().dstSet(depthSets[slot]).dstBinding(0).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).pImageInfo(img.slice(0, 1));
            w.get(1).sType$Default().dstSet(depthSets[slot]).dstBinding(1).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(img.slice(1, 1));
            w.get(2).sType$Default().dstSet(depthSets[slot]).dstBinding(2).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(buf.slice(0, 1));
            VK10.vkUpdateDescriptorSets(ctx.vk(), w, null);
        }
    }

    /** Resamples the render-res linear view-Z guide into the display-res image NUMOS reads. */
    public void recordDepth(VkCommandBuffer cmd, long srcViewZView, int srcW, int srcH) {
        ring = (ring + 1) % RING;
        writeDepthDescriptors(ring, srcViewZView);
        MemorySegment p = MemorySegment.ofAddress(depthParamsBuf[ring].mapped).reinterpret(16L);
        p.set(java.lang.foreign.ValueLayout.JAVA_INT, 0, srcW);
        p.set(java.lang.foreign.ValueLayout.JAVA_INT, 4, srcH);
        p.set(java.lang.foreign.ValueLayout.JAVA_FLOAT, 8, 5.0e5f);
        p.set(java.lang.foreign.ValueLayout.JAVA_FLOAT, 12, 1.0e30f);
        depthParamsBuf[ring].flush(0L, 16L);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, depthPipeline);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, depthLayout, 0,
                    stack.longs(depthSets[ring]), null);
            VK10.vkCmdDispatch(cmd, (width + 7) / 8, (height + 7) / 8, 1);
        }
    }

    /**
     * Projects the previous frame's NUMOS cloud shadow map onto a camera-centred XZ grid at the
     * previous camera position. {@code targetView} is the R16F world-space transmittance image the
     * world pipeline samples; returns false when NUMOS has no usable args or shadow map yet.
     */
    public boolean recordCloudShadow(VkCommandBuffer cmd, NumosRuntime rt, long targetView,
                                     float centerX, float centerY, float centerZ, float halfExtent) {
        if (rt.argsAddress == 0L || rt.argsSize <= 0 || rt.argsSize > 8192 || rt.cloudShadowMapView == 0L) {
            return false;
        }
        shadowRing = (shadowRing + 1) % RING;
        int slot = shadowRing;
        MemorySegment argsDst = MemorySegment.ofAddress(shadowArgsBuf[slot].mapped).reinterpret(8192L);
        MemorySegment argsSrc = MemorySegment.ofAddress(rt.argsAddress).reinterpret(rt.argsSize);
        MemorySegment.copy(argsSrc, 0L, argsDst, 0L, rt.argsSize);
        shadowArgsBuf[slot].flush(0L, rt.argsSize);
        MemorySegment pp = MemorySegment.ofAddress(shadowParamsBuf[slot].mapped).reinterpret(32L);
        var I = java.lang.foreign.ValueLayout.JAVA_INT;
        var F = java.lang.foreign.ValueLayout.JAVA_FLOAT;
        pp.set(I, 0, CLOUD_SHADOW_SIZE);
        pp.set(I, 4, CLOUD_SHADOW_SIZE);
        pp.set(F, 8, halfExtent);
        pp.set(F, 12, 0f);
        pp.set(F, 16, centerX);
        pp.set(F, 20, centerY);
        pp.set(F, 24, centerZ);
        pp.set(F, 28, 0f);
        shadowParamsBuf[slot].flush(0L, 32L);
        writeShadowSet(slot, rt.cloudShadowMapView, targetView);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, shadowPipeline);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, shadowLayout, 0,
                    stack.longs(shadowSets[slot]), null);
            VK10.vkCmdDispatch(cmd, (CLOUD_SHADOW_SIZE + 7) / 8, (CLOUD_SHADOW_SIZE + 7) / 8, 1);
        }
        return true;
    }

    private void writeShadowSet(int slot, long shadowMapView, long targetView) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorBufferInfo.Buffer buf = VkDescriptorBufferInfo.calloc(2, stack);
            buf.get(0).buffer(shadowArgsBuf[slot].handle).offset(0L).range(8192L);
            buf.get(1).buffer(shadowParamsBuf[slot].handle).offset(0L).range(32L);
            VkDescriptorImageInfo.Buffer img = VkDescriptorImageInfo.calloc(2, stack);
            img.get(0).imageView(shadowMapView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            img.get(1).imageView(targetView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            VkDescriptorImageInfo.Buffer samp = VkDescriptorImageInfo.calloc(1, stack);
            samp.get(0).sampler(cloudNoiseSampler);
            VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(5, stack);
            w.get(0).sType$Default().dstSet(shadowSets[slot]).dstBinding(0).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(buf.slice(0, 1));
            w.get(1).sType$Default().dstSet(shadowSets[slot]).dstBinding(1).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(buf.slice(1, 1));
            w.get(2).sType$Default().dstSet(shadowSets[slot]).dstBinding(2).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).pImageInfo(img.slice(0, 1));
            w.get(3).sType$Default().dstSet(shadowSets[slot]).dstBinding(3).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLER).pImageInfo(samp.slice(0, 1));
            w.get(4).sType$Default().dstSet(shadowSets[slot]).dstBinding(4).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(img.slice(1, 1));
            VK10.vkUpdateDescriptorSets(ctx.vk(), w, null);
        }
    }

    private long signature(long sceneView, long outputView, NumosRuntime rt) {
        long[] vals = {sceneView, outputView, linearViewZ.view, rt.transmittanceLutView,
                rt.multiscatteringLutView, rt.skyViewLutView, rt.cloudSkyTransmittanceLutView,
                rt.cloudShadowMapView, rt.cloudSecondaryLutView, rt.cloudRenderView, rt.cloudDepthView,
                rt.apFarScatterView, rt.apFarTransmittanceView, rt.nightStarlightLowView, rt.nightMoonView,
                rt.nightStarCells, rt.nightStars, rt.nightMilkyWay, dummyBuffer.handle};
        long h = 1469598103934665603L;
        for (long v : vals) {
            h ^= v;
            h *= 1099511628211L;
        }
        return h;
    }

    /**
     * Uploads this frame's camera/args/params and runs the composite over the display-res scene.
     * {@code sceneView} is the display-res scene image (rrOutput); {@code outputView} receives the
     * NUMOS-composited result (still ACEScg scene-linear).
     */
    public void recordComposite(VkCommandBuffer cmd, long sceneView, long outputView, NumosRuntime rt,
                                float gain, boolean skyEnabled, boolean cloudsEnabled, int frameIndex) {
        MemorySegment camDst = MemorySegment.ofAddress(cameraBuf[ring].mapped).reinterpret(4096L);
        rt.copyCameraTo(camDst);
        cameraBuf[ring].flush(0L, Math.min(rt.cameraBytes(), 4096));
        if (rt.argsSize > 0 && rt.argsSize <= 8192) {
            MemorySegment src = MemorySegment.ofAddress(rt.argsAddress).reinterpret(rt.argsSize);
            MemorySegment dst = MemorySegment.ofAddress(argsBuf[ring].mapped).reinterpret(8192L);
            MemorySegment.copy(src, 0L, dst, 0L, rt.argsSize);
            argsBuf[ring].flush(0L, rt.argsSize);
        }
        MemorySegment pp = MemorySegment.ofAddress(paramsBuf[ring].mapped).reinterpret(32L);
        var F = java.lang.foreign.ValueLayout.JAVA_FLOAT;
        var I = java.lang.foreign.ValueLayout.JAVA_INT;
        pp.set(F, 0, gain);
        pp.set(F, 4, skyEnabled ? 1f : 0f);
        pp.set(F, 8, cloudsEnabled ? 1f : 0f);
        pp.set(F, 12, 1.0e29f);
        pp.set(I, 16, frameIndex);
        paramsBuf[ring].flush(0L, 32L);
        long sig = signature(sceneView, outputView, rt);
        if (sig != boundSignature) {
            boundSignature = sig;
            numosStarCells = rt.nightStarCells;
            numosStars = rt.nightStars;
            numosMilkyWay = rt.nightMilkyWay;
            for (int i = 0; i < RING; i++) {
                writeBridgeSet(i, sceneView, outputView, rt);
            }
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0,
                    stack.longs(sets[ring]), null);
            VK10.vkCmdDispatch(cmd, (width + 7) / 8, (height + 7) / 8, 1);
        }
    }

    public void destroy() {
        if (destroyed) {
            return;
        }
        VkDevice vk = ctx.vk();
        VK10.vkDestroyPipeline(vk, pipeline, null);
        VK10.vkDestroyPipelineLayout(vk, layout, null);
        VK10.vkDestroyDescriptorPool(vk, pool, null);
        VK10.vkDestroyDescriptorSetLayout(vk, dsl, null);
        VK10.vkDestroyPipeline(vk, depthPipeline, null);
        VK10.vkDestroyPipelineLayout(vk, depthLayout, null);
        VK10.vkDestroyDescriptorPool(vk, depthPool, null);
        VK10.vkDestroyDescriptorSetLayout(vk, depthDsl, null);
        VK10.vkDestroyPipeline(vk, shadowPipeline, null);
        VK10.vkDestroyPipelineLayout(vk, shadowLayout, null);
        VK10.vkDestroyDescriptorPool(vk, shadowPool, null);
        VK10.vkDestroyDescriptorSetLayout(vk, shadowDsl, null);
        VK10.vkDestroySampler(vk, skyViewSampler, null);
        VK10.vkDestroySampler(vk, cloudNoiseSampler, null);
        linearViewZ.destroy();
        for (int i = 0; i < RING; i++) {
            cameraBuf[i].destroy();
            argsBuf[i].destroy();
            paramsBuf[i].destroy();
            depthParamsBuf[i].destroy();
            shadowArgsBuf[i].destroy();
            shadowParamsBuf[i].destroy();
        }
        dummyBuffer.destroy();
        destroyed = true;
    }
}
