// NRD result composition: unpacks REBLUR's YCoCg diffuse and specular outputs back to scene-linear
// radiance and sums them into the trace color buffer DLSS-SR consumes. REBLUR only writes pixels
// inside CommonSettings::denoisingRange, so out-of-range pixels (sky) keep their raw trace radiance.
//
// The diffuse output is in demodulated (albedo-divided) space, matching prepare.comp.slang; it is
// re-modulated here with the same clamped albedo. Specular output is already radiance.

[[vk::binding(0, 0)]] [format("rgba16f")] public RWTexture2D<float4> denoisedDiff;
[[vk::binding(1, 0)]] [format("rgba16f")] public RWTexture2D<float4> denoisedSpec;
[[vk::binding(2, 0)]] [format("rgba16f")] public RWTexture2D<float4> traceColor;
[[vk::binding(3, 0)]] [format("r32f")] public RWTexture2D<float> gViewZ;
[[vk::binding(4, 0)]] [format("rgba16f")] public RWTexture2D<float4> gAlbedo;
// SIGMA shadow output (sqrt-packed visibility written by NRD) and the unshadowed primary celestial
// direct term extracted by world.rgen while its shadow is being denoised.
[[vk::binding(5, 0)]] [format("rgba16f")] public RWTexture2D<float4> nrdShadowTerm;
[[vk::binding(6, 0)]] [format("r16f")] public RWTexture2D<float> nrdShadow;

// Must match DEMOD_ALBEDO_MIN in prepare.comp.slang.
static const float DEMOD_ALBEDO_MIN = 0.01;

public struct NrdCompositePush {
    public float denoisingRange;
};

[[vk::push_constant]] public NrdCompositePush pc;

float3 yCoCgToLinear(float3 c) {
    float t = c.x - c.z;
    float3 r;
    r.y = c.x + c.z;
    r.x = t + c.y;
    r.z = t - c.y;
    return max(r, 0.0);
}

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 dispatchId : SV_DispatchThreadID) {
    uint w, h;
    traceColor.GetDimensions(w, h);
    if (dispatchId.x >= w || dispatchId.y >= h) {
        return;
    }
    int2 pix = int2(dispatchId.xy);
    if (gViewZ[pix] >= pc.denoisingRange) {
        return; // sky / unoccluded: REBLUR leaves these pixels untouched; keep the raw trace color
    }
    float3 demodAlbedo = max(gAlbedo[pix].rgb, float3(DEMOD_ALBEDO_MIN));
    float3 diffuse = yCoCgToLinear(denoisedDiff[pix].rgb) * demodAlbedo;
    float3 specular = yCoCgToLinear(denoisedSpec[pix].rgb);
    // SIGMA stores sqrt(shadow); SIGMA_BackEnd_UnpackShadow squares it. Zero shadowTerm (pixels whose
    // shadow was not extracted, including tinted/underwater ones) makes this contribution vanish.
    float shadowPacked = nrdShadow[pix];
    float shadow = shadowPacked * shadowPacked;
    float3 shadowedDirect = nrdShadowTerm[pix].rgb * shadow;
    traceColor[pix] = float4(diffuse + specular + shadowedDirect, 1.0);
}
