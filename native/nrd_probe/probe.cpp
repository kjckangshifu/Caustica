// Offline probe: prints NRD struct sizes/offsets, default-initialized settings templates (hex) and
// dumps the instance description for a REBLUR_DIFFUSE_SPECULAR setup. Used to transcribe/verify the
// Java-side FFM layout constants in NrdLibrary.
#include <cstddef>
#include <cstdio>
#include <cstdint>
#include <cstring>
#include "NRD.h"

using namespace nrd;

#define P_SIZE(T) std::printf("sizeof %-36s = %zu\n", #T, sizeof(T))
#define P_OFF(T, F) std::printf("offset %-28s . %-44s = %zu\n", #T, #F, offsetof(T, F))

template <typename T>
static void dumpBytes(const char* name, const T& value) {
    const auto* p = reinterpret_cast<const uint8_t*>(&value);
    std::printf("default %s (%zu bytes):\n", name, sizeof(T));
    for (size_t i = 0; i < sizeof(T); i++) {
        if (i % 16 == 0) std::printf("  ");
        std::printf("%02x", p[i]);
        if (i % 16 == 15 || i + 1 == sizeof(T)) std::printf("\n");
    }
}

static void dumpLayouts() {
    P_SIZE(InstanceCreationDesc);
    P_OFF(InstanceCreationDesc, denoisers);
    P_OFF(InstanceCreationDesc, denoisersNum);
    P_SIZE(DenoiserDesc);
    P_OFF(DenoiserDesc, identifier);
    P_OFF(DenoiserDesc, denoiser);

    P_SIZE(LibraryDesc);
    P_OFF(LibraryDesc, spirvBindingOffsets);
    P_OFF(LibraryDesc, versionMajor);
    P_OFF(LibraryDesc, normalEncoding);
    using Offs = SPIRVBindingOffsets;
    P_SIZE(Offs);
    P_OFF(Offs, samplerOffset);
    P_OFF(Offs, textureOffset);
    P_OFF(Offs, constantBufferOffset);
    P_OFF(Offs, storageTextureAndBufferOffset);

    P_SIZE(CommonSettings);
    P_OFF(CommonSettings, viewToClipMatrix);
    P_OFF(CommonSettings, viewToClipMatrixPrev);
    P_OFF(CommonSettings, worldToViewMatrix);
    P_OFF(CommonSettings, worldToViewMatrixPrev);
    P_OFF(CommonSettings, worldPrevToWorldMatrix);
    P_OFF(CommonSettings, motionVectorScale);
    P_OFF(CommonSettings, cameraJitter);
    P_OFF(CommonSettings, cameraJitterPrev);
    P_OFF(CommonSettings, resourceSize);
    P_OFF(CommonSettings, resourceSizePrev);
    P_OFF(CommonSettings, rectSize);
    P_OFF(CommonSettings, rectSizePrev);
    P_OFF(CommonSettings, viewZScale);
    P_OFF(CommonSettings, timeDeltaBetweenFrames);
    P_OFF(CommonSettings, denoisingRange);
    P_OFF(CommonSettings, disocclusionThreshold);
    P_OFF(CommonSettings, disocclusionThresholdAlternate);
    P_OFF(CommonSettings, splitScreen);
    P_OFF(CommonSettings, debug);
    P_OFF(CommonSettings, rectOrigin);
    P_OFF(CommonSettings, frameIndex);
    P_OFF(CommonSettings, accumulationMode);
    P_OFF(CommonSettings, isMotionVectorInWorldSpace);
    P_OFF(CommonSettings, isHistoryConfidenceAvailable);
    P_OFF(CommonSettings, isDisocclusionThresholdMixAvailable);
    P_OFF(CommonSettings, enableValidation);

    P_SIZE(ReblurSettings);
    P_OFF(ReblurSettings, hitDistanceParameters);
    P_OFF(ReblurSettings, maxAccumulatedFrameNum);
    P_OFF(ReblurSettings, maxFastAccumulatedFrameNum);
    P_OFF(ReblurSettings, maxStabilizedFrameNum);
    P_OFF(ReblurSettings, historyFixFrameNum);
    P_OFF(ReblurSettings, historyFixBasePixelStride);
    P_OFF(ReblurSettings, diffusePrepassBlurRadius);
    P_OFF(ReblurSettings, specularPrepassBlurRadius);
    P_OFF(ReblurSettings, minHitDistanceWeight);
    P_OFF(ReblurSettings, minBlurRadius);
    P_OFF(ReblurSettings, maxBlurRadius);
    P_OFF(ReblurSettings, lobeAngleFraction);
    P_OFF(ReblurSettings, roughnessFraction);
    P_OFF(ReblurSettings, planeDistanceSensitivity);
    P_OFF(ReblurSettings, fireflySuppressorMinRelativeScale);
    P_OFF(ReblurSettings, hitDistanceReconstructionMode);
    P_OFF(ReblurSettings, enableAntiFirefly);
    P_OFF(ReblurSettings, returnHistoryLengthInsteadOfOcclusion);

    P_SIZE(ReblurHitDistanceParameters);
    P_OFF(ReblurHitDistanceParameters, A);
    P_OFF(ReblurHitDistanceParameters, B);
    P_OFF(ReblurHitDistanceParameters, C);

    P_SIZE(InstanceDesc);
    P_OFF(InstanceDesc, constantBufferAndSamplersSpaceIndex);
    P_OFF(InstanceDesc, resourcesSpaceIndex);
    P_OFF(InstanceDesc, constantBufferRegisterIndex);
    P_OFF(InstanceDesc, samplersBaseRegisterIndex);
    P_OFF(InstanceDesc, resourcesBaseRegisterIndex);
    P_OFF(InstanceDesc, constantBufferMaxDataSize);
    P_OFF(InstanceDesc, samplers);
    P_OFF(InstanceDesc, samplersNum);
    P_OFF(InstanceDesc, shaderEntryPoint);
    P_OFF(InstanceDesc, pipelines);
    P_OFF(InstanceDesc, pipelinesNum);
    P_OFF(InstanceDesc, permanentPool);
    P_OFF(InstanceDesc, permanentPoolSize);
    P_OFF(InstanceDesc, transientPool);
    P_OFF(InstanceDesc, transientPoolSize);
    P_OFF(InstanceDesc, descriptorPoolDesc);

    P_SIZE(PipelineDesc);
    P_OFF(PipelineDesc, computeShaderSPIRV);
    P_OFF(PipelineDesc, resourceRanges);
    P_OFF(PipelineDesc, resourceRangesNum);
    P_OFF(PipelineDesc, hasConstantData);
    P_OFF(PipelineDesc, shaderIdentifier);
    P_SIZE(ComputeShaderDesc);
    P_SIZE(ResourceRangeDesc);

    P_SIZE(DispatchDesc);
    P_OFF(DispatchDesc, name);
    P_OFF(DispatchDesc, identifier);
    P_OFF(DispatchDesc, resources);
    P_OFF(DispatchDesc, resourcesNum);
    P_OFF(DispatchDesc, constantBufferData);
    P_OFF(DispatchDesc, constantBufferDataSize);
    P_OFF(DispatchDesc, constantBufferDataMatchesPreviousDispatch);
    P_OFF(DispatchDesc, pipelineIndex);
    P_OFF(DispatchDesc, gridWidth);
    P_OFF(DispatchDesc, gridHeight);

    P_SIZE(ResourceDesc);
    P_OFF(ResourceDesc, descriptorType);
    P_OFF(ResourceDesc, type);
    P_OFF(ResourceDesc, indexInPool);
    P_SIZE(TextureDesc);
    P_SIZE(DescriptorPoolDesc);
    P_OFF(DescriptorPoolDesc, perSetTexturesMaxNum);
    P_OFF(DescriptorPoolDesc, perSetStorageTexturesMaxNum);
    P_OFF(DescriptorPoolDesc, totalTexturesNum);
    P_OFF(DescriptorPoolDesc, totalStorageTexturesNum);
    P_OFF(DescriptorPoolDesc, setsMaxNum);

    std::printf("enum: DescriptorType TEXTURE=%u STORAGE_TEXTURE=%u\n",
                (uint32_t)DescriptorType::TEXTURE, (uint32_t)DescriptorType::STORAGE_TEXTURE);
    std::printf("enum: denoiser REBLUR_DIFFUSE_SPECULAR=%u SIGMA_SHADOW=%u REFERENCE=%u\n",
                (uint32_t)Denoiser::REBLUR_DIFFUSE_SPECULAR, (uint32_t)Denoiser::SIGMA_SHADOW,
                (uint32_t)Denoiser::REFERENCE);
    std::printf("enum: res IN_MV=%u IN_NORMAL_ROUGHNESS=%u IN_VIEWZ=%u IN_DIFF_RADIANCE_HITDIST=%u "
                "IN_SPEC_RADIANCE_HITDIST=%u OUT_DIFF_RADIANCE_HITDIST=%u OUT_SPEC_RADIANCE_HITDIST=%u "
                "PERMANENT_POOL=%u TRANSIENT_POOL=%u\n",
                (uint32_t)ResourceType::IN_MV, (uint32_t)ResourceType::IN_NORMAL_ROUGHNESS,
                (uint32_t)ResourceType::IN_VIEWZ, (uint32_t)ResourceType::IN_DIFF_RADIANCE_HITDIST,
                (uint32_t)ResourceType::IN_SPEC_RADIANCE_HITDIST, (uint32_t)ResourceType::OUT_DIFF_RADIANCE_HITDIST,
                (uint32_t)ResourceType::OUT_SPEC_RADIANCE_HITDIST, (uint32_t)ResourceType::PERMANENT_POOL,
                (uint32_t)ResourceType::TRANSIENT_POOL);
    std::printf("enum: sampler NEAREST_CLAMP=%u LINEAR_CLAMP=%u\n",
                (uint32_t)Sampler::NEAREST_CLAMP, (uint32_t)Sampler::LINEAR_CLAMP);
    std::printf("enum: hitDistRecon OFF=%u AREA_3X3=%u AREA_5X5=%u\n",
                (uint32_t)HitDistanceReconstructionMode::OFF,
                (uint32_t)HitDistanceReconstructionMode::AREA_3X3,
                (uint32_t)HitDistanceReconstructionMode::AREA_5X5);
    std::printf("enum: accMode CONTINUE=%u RESTART=%u CLEAR_AND_RESTART=%u\n",
                (uint32_t)AccumulationMode::CONTINUE, (uint32_t)AccumulationMode::RESTART,
                (uint32_t)AccumulationMode::CLEAR_AND_RESTART);

    dumpBytes("CommonSettings", CommonSettings{});
    dumpBytes("ReblurSettings", ReblurSettings{});
    std::printf("----\n");
}

static const char* fmtName(Format f) {
    switch (f) {
        case Format::R8_UNORM: return "R8_UNORM";
        case Format::RG8_UNORM: return "RG8_UNORM";
        case Format::RGBA8_UNORM: return "RGBA8_UNORM";
        case Format::RGBA8_SNORM: return "RGBA8_SNORM";
        case Format::RGBA8_SRGB: return "RGBA8_SRGB";
        case Format::R16_SFLOAT: return "R16_SFLOAT";
        case Format::RG16_SFLOAT: return "RG16_SFLOAT";
        case Format::RGBA16_SFLOAT: return "RGBA16_SFLOAT";
        case Format::RGBA16_UNORM: return "RGBA16_UNORM";
        case Format::R32_SFLOAT: return "R32_SFLOAT";
        case Format::RGBA32_SFLOAT: return "RGBA32_SFLOAT";
        case Format::R11_G11_B10_UFLOAT: return "R11_G11_B10_UFLOAT";
        case Format::R10_G10_B10_A2_UNORM: return "R10_G10_B10_A2_UNORM";
        default: return "?";
    }
}

static const char* resName(ResourceType t) {
    switch (t) {
        case ResourceType::IN_MV: return "IN_MV";
        case ResourceType::IN_NORMAL_ROUGHNESS: return "IN_NORMAL_ROUGHNESS";
        case ResourceType::IN_VIEWZ: return "IN_VIEWZ";
        case ResourceType::IN_DIFF_RADIANCE_HITDIST: return "IN_DIFF_RADIANCE_HITDIST";
        case ResourceType::IN_SPEC_RADIANCE_HITDIST: return "IN_SPEC_RADIANCE_HITDIST";
        case ResourceType::OUT_DIFF_RADIANCE_HITDIST: return "OUT_DIFF_RADIANCE_HITDIST";
        case ResourceType::OUT_SPEC_RADIANCE_HITDIST: return "OUT_SPEC_RADIANCE_HITDIST";
        case ResourceType::PERMANENT_POOL: return "PERMANENT_POOL";
        case ResourceType::TRANSIENT_POOL: return "TRANSIENT_POOL";
        default: return "?";
    }
}

static void dumpInstance(const DenoiserDesc* denoisers, uint32_t num) {
    Instance* instance = nullptr;
    InstanceCreationDesc desc = {};
    desc.denoisers = denoisers;
    desc.denoisersNum = num;
    Result r = CreateInstance(desc, instance);
    std::printf("CreateInstance rc=%u\n", (uint32_t)r);
    if (r != Result::SUCCESS || !instance) return;

    const InstanceDesc& id = *GetInstanceDesc(*instance);
    std::printf("instance: pipelines=%u permanentPool=%u transientPool=%u samplers=%u entry=%s\n",
                id.pipelinesNum, id.permanentPoolSize, id.transientPoolSize, id.samplersNum, id.shaderEntryPoint);
    std::printf("  cbSpace=%u resSpace=%u cbReg=%u sampBase=%u resBase=%u cbMaxData=%u\n",
                id.constantBufferAndSamplersSpaceIndex, id.resourcesSpaceIndex, id.constantBufferRegisterIndex,
                id.samplersBaseRegisterIndex, id.resourcesBaseRegisterIndex, id.constantBufferMaxDataSize);
    std::printf("  poolDesc: perSetTex=%u perSetStorage=%u totalTex=%u totalStorage=%u setsMax=%u\n",
                id.descriptorPoolDesc.perSetTexturesMaxNum, id.descriptorPoolDesc.perSetStorageTexturesMaxNum,
                id.descriptorPoolDesc.totalTexturesNum, id.descriptorPoolDesc.totalStorageTexturesNum,
                id.descriptorPoolDesc.setsMaxNum);
    for (uint32_t i = 0; i < id.samplersNum; i++)
        std::printf("  sampler[%u] = %u\n", i, (uint32_t)id.samplers[i]);
    for (uint32_t i = 0; i < id.permanentPoolSize; i++)
        std::printf("  perm[%u] fmt=%s(%u) ds=%u\n", i, fmtName(id.permanentPool[i].format),
                    (uint32_t)id.permanentPool[i].format, id.permanentPool[i].downsampleFactor);
    for (uint32_t i = 0; i < id.transientPoolSize; i++)
        std::printf("  trans[%u] fmt=%s(%u) ds=%u\n", i, fmtName(id.transientPool[i].format),
                    (uint32_t)id.transientPool[i].format, id.transientPool[i].downsampleFactor);
    std::printf("  pipelines:\n");
    for (uint32_t p = 0; p < id.pipelinesNum; p++) {
        const PipelineDesc& pd = id.pipelines[p];
        std::printf("  pipe[%2u] %-52s spirv=%6zu ranges=%u:", p, pd.shaderIdentifier,
                    pd.computeShaderSPIRV.size, pd.resourceRangesNum);
        for (uint32_t j = 0; j < pd.resourceRangesNum; j++)
            std::printf(" [%s n=%u]", pd.resourceRanges[j].descriptorType == DescriptorType::STORAGE_TEXTURE
                            ? "STORAGE" : "TEXTURE",
                        pd.resourceRanges[j].descriptorsNum);
        std::printf(" hasConst=%d\n", pd.hasConstantData ? 1 : 0);
    }
    // First dispatch: dump resources + constant buffer size.
    const Identifier ids[] = {denoisers[0].identifier};
    const DispatchDesc* dd = nullptr;
    uint32_t ddNum = 0;
    CommonSettings cs = {};
    Result setRc = SetCommonSettings(*instance, cs);
    std::printf("  SetCommonSettings(default) rc=%u\n", (uint32_t)setRc);
    if (num > 0) {
        ReblurSettings rs = {};
        if (denoisers[0].denoiser == Denoiser::REBLUR_DIFFUSE_SPECULAR)
            nrd::SetDenoiserSettings(*instance, denoisers[0].identifier, &rs);
    }
    Result drc = GetComputeDispatches(*instance, ids, 1, dd, ddNum);
    std::printf("  GetComputeDispatches rc=%u num=%u\n", (uint32_t)drc, ddNum);
    for (uint32_t i = 0; i < ddNum; i++) {
        const DispatchDesc& d = dd[i];
        std::printf("  dispatch[%u] name=%s pipe=%u grid=%ux%u res=%u csize=%u matchPrev=%d\n",
                    i, d.name ? d.name : "?", d.pipelineIndex, d.gridWidth, d.gridHeight, d.resourcesNum,
                    d.constantBufferDataSize, d.constantBufferDataMatchesPreviousDispatch ? 1 : 0);
        for (uint32_t j = 0; j < d.resourcesNum; j++) {
            const ResourceDesc& rd = d.resources[j];
            std::printf("    res[%u] %s desc=%s poolIdx=%u\n", j,
                        rd.type == ResourceType::PERMANENT_POOL ? "PERMANENT_POOL"
                        : rd.type == ResourceType::TRANSIENT_POOL ? "TRANSIENT_POOL" : resName(rd.type),
                        rd.descriptorType == DescriptorType::STORAGE_TEXTURE ? "STORAGE" : "TEXTURE",
                        rd.indexInPool);
        }
    }
    DestroyInstance(*instance);
    std::printf("----\n");
}

int main() {
    const LibraryDesc& lib = *GetLibraryDesc();
    std::printf("library v%u.%u.%u normalEnc=%u roughEnc=%u denoisers=%u\n", lib.versionMajor, lib.versionMinor,
                lib.versionBuild, (uint32_t)lib.normalEncoding, (uint32_t)lib.roughnessEncoding,
                lib.supportedDenoisersNum);
    std::printf("spirv offsets: sampler=%u texture=%u cb=%u storage=%u\n",
                lib.spirvBindingOffsets.samplerOffset, lib.spirvBindingOffsets.textureOffset,
                lib.spirvBindingOffsets.constantBufferOffset, lib.spirvBindingOffsets.storageTextureAndBufferOffset);
    dumpLayouts();

    {
        DenoiserDesc d = {(Identifier)Denoiser::REBLUR_DIFFUSE_SPECULAR, Denoiser::REBLUR_DIFFUSE_SPECULAR};
        std::printf("== REBLUR_DIFFUSE_SPECULAR only ==\n");
        dumpInstance(&d, 1);
    }
    return 0;
}
