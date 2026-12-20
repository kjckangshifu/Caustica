// NRD input preparation: converts Caustica's guide buffers and the raw diffuse/specular trace split
// into the exact channel layouts REBLUR expects (YCoCg radiance + normalized hit distance, oct-packed
// normal/roughness, UV-unit screen motion).
//
// The diffuse/specular signal images are converted in place: nothing downstream of this pass reads
// the raw radiance + raw hit distance again.
//
// Mirrors NRD.hlsli 4.17.3: _NRD_LinearToYCoCg, REBLUR_FrontEnd_GetNormHitDist,
// _NRD_EncodeNormalRoughness101010 (NRD_NORMAL_ENCODING=R10_G10_B10_A2_UNORM, roughness linear).
// The hit-distance parameters must match the ReblurSettings block built in RtNrd (Reblur defaults
// A=3.0, B=0.1, C=20.0).

[[vk::binding(0, 0)]] [format("rgba16f")] public RWTexture2D<float4> diffSignal;  // rgb diffuse radiance, a raw hitT
[[vk::binding(1, 0)]] [format("rgba16f")] public RWTexture2D<float4> specSignal;  // rgb specular radiance, a raw hitT
[[vk::binding(2, 0)]] [format("rgba16f")] public RWTexture2D<float4> gNormal;     // xyz world normal, w linear roughness
[[vk::binding(3, 0)]] [format("rg16f")] public RWTexture2D<float2> gMotion;      // render-pixel motion (prev - cur)
[[vk::binding(4, 0)]] [format("r32f")] public RWTexture2D<float> gViewZ;         // linear positive view-space depth

[[vk::binding(5, 0)]] [format("rg16f")] public RWTexture2D<float2> nrdMv;            // IN_MV
[[vk::binding(6, 0)]] [format("rgb10a2")] public RWTexture2D<float4> nrdNormalRough; // IN_NORMAL_ROUGHNESS
[[vk::binding(7, 0)]] [format("rgba16f")] public RWTexture2D<float4> gAlbedo;       // diffuse albedo (demodulation factor)

static const float3 HIT_DIST_PARAMS = float3(3.0, 0.1, 20.0);
// Diffuse radiance is demodulated by the primary diffuse albedo before NRD and re-modulated in the
// composite pass: REBLUR is geometry-guided only, so feeding it irradiance instead of color removes
// color bleeding across coplanar material boundaries. Same clamp must be used in composite.comp.slang.
static const float DEMOD_ALBEDO_MIN = 0.01;
static const float NRD_EPS = 1.0e-6;
static const float NRD_FP16_MAX = 65504.0;

float nrdHitDistanceNormalization(float viewZ, float roughness) {
    float smc = 1.0 - exp2(-200.0 * roughness * roughness);
    smc *= pow(saturate(roughness), 0.5);
    return (HIT_DIST_PARAMS.x + abs(viewZ) * HIT_DIST_PARAMS.y) * lerp(HIT_DIST_PARAMS.z, 1.0, smc);
}

float nrdNormHit(float hitDist, float viewZ, float roughness) {
    if (hitDist <= 0.0) {
        return 0.0; // skipped lobe (probabilistic diffuse/specular split); NRD reconstructs it spatially
    }
    float f = nrdHitDistanceNormalization(viewZ, roughness);
    return max(saturate(hitDist / f), NRD_EPS);
}

float3 linearToYCoCg(float3 c) {
    return float3(
            dot(c, float3(0.25, 0.5, 0.25)),
            dot(c, float3(0.5, 0.0, -0.5)),
            dot(c, float3(-0.25, 0.5, -0.25)));
}

float3 encodeNormalRoughness1010(float3 n, float roughness) {
    n /= (abs(n.x) + abs(n.y) + abs(n.z) + 1.0e-8);
    float3 r;
    r.y = n.y * 0.5 + 0.5;
    r.x = n.x * 0.5 + r.y;
    r.y -= n.x * 0.5;
    // 10 bits is too much for roughness; keep it linear but non-zero so it cannot flip the n.z sign.
    roughness = max(roughness, 1.5 / 512.0);
    float s = n.z < 0.0 ? -roughness : roughness;
    r.z = s * 0.5 + 0.5;
    return r;
}

float sanitize1(float v) {
    return (isnan(v) || isinf(v)) ? 0.0 : clamp(v, 0.0, NRD_FP16_MAX);
}

float3 sanitize3(float3 v) {
    return float3(sanitize1(v.x), sanitize1(v.y), sanitize1(v.z));
}

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 dispatchId : SV_DispatchThreadID) {
    uint w, h;
    diffSignal.GetDimensions(w, h);
    if (dispatchId.x >= w || dispatchId.y >= h) {
        return;
    }
    int2 pix = int2(dispatchId.xy);
    float4 diffRaw = diffSignal[pix];
    float4 specRaw = specSignal[pix];
    float4 normalRoughness = gNormal[pix];
    float2 motion = gMotion[pix];
    float viewZ = max(gViewZ[pix], 1.0e-3);
    float roughness = saturate(normalRoughness.w);

    float3 n = normalRoughness.xyz;
    if (dot(n, n) < 0.25) {
        n = float3(0.0, 0.0, 1.0); // sky / untouched guide: keep a valid unit normal
    }

    // Motion vectors: pixel -> UV (NRD expects pixelUvPrev = pixelUv + mv.xy).
    nrdMv[pix] = motion / float2(w, h);
    nrdNormalRough[pix] = float4(encodeNormalRoughness1010(normalize(n), roughness), 0.0);
    // Diffuse channel demodulation: every diffuse-channel term (primary direct + continuation) is
    // proportional to the primary diffuse albedo, so dividing by it yields an albedo-independent
    // irradiance signal. Specular radiance keeps its color (no F0 demodulation yet).
    float3 demodAlbedo = max(gAlbedo[pix].rgb, float3(DEMOD_ALBEDO_MIN));
    float3 diffIrradiance = diffRaw.rgb / demodAlbedo;
    diffSignal[pix] = float4(linearToYCoCg(sanitize3(diffIrradiance)), nrdNormHit(diffRaw.w, viewZ, roughness));
    specSignal[pix] = float4(linearToYCoCg(sanitize3(specRaw.rgb)), nrdNormHit(specRaw.w, viewZ, roughness));
}
