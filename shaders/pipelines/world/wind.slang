// Vegetation wind. Wind-flagged cutout quads live in per-section updatable wind BLASes whose vertices are
// actually deformed on the CPU every frame with the same field defined here (RtWind.java mirrors windSwing,
// windWeight and windDistanceFade). Nearby sections within WIND_FADE_END are updated; displacement fades to
// nothing at WIND_FADE_END so distant static sections stay continuous, and the shader applies the same fade
// to its normal tilt and motion vector.
//
// Two primitive classes share one field: bending plants (grass, flowers, crops, saplings, vines, ...)
// ride one slow coherent wave with a low spatial frequency, so a whole blade — and the crossed quad pair
// it is built from — bends as a single body instead of shearing through itself, and the sway reads as a
// lean at any wind strength. Leaves rustle with a faster per-vertex flutter, a smaller amplitude and a
// shading-normal tilt for moving highlights. Multi-block plant chains carry a baked vertical span so the
// whole plant bends continuously from its physical root (bottom for upright plants, top for hanging
// chains); leaf quads carry no span and use fractional height.

import world_common;

public static const float WIND_PLANT_AMPLITUDE = 0.08;  // tip displacement in blocks at strength 1
public static const float WIND_LEAF_AMPLITUDE = 0.025;  // leaf rustle displacement in blocks
public static const float WIND_FADE_START = 32.0;       // full displacement out to here (blocks)
public static const float WIND_FADE_END = 48.0;         // zero displacement from here outward
public static const float2 WIND_DIRECTION = normalize(float2(0.82, 0.57)); // gust travel in world XZ

// Radial fade shared with RtWind so updated and static sections meet seamlessly. Shader `cam` is
// WorldPush.camOffset (camera in the terrain's rebased frame), matching the rebased hit position.
public float windDistanceFade(float3 rebasedPos, float3 cam) {
    float d = length(rebasedPos.xz - cam.xz);
    return saturate((WIND_FADE_END - d) / (WIND_FADE_END - WIND_FADE_START));
}

// Root-relative height: 0 at the fixed root, 1 at the free tip. Plants carry a per-primitive linear
// span over the whole vertical chain (aux0 * worldY + aux1, in world-space Y = rebased Y + blockY),
// so multi-block plants bend continuously from their bottom root. Leaves store a zero span and use
// their fractional block height; hanging chains without a span fall back to top-rooted height.
public float windRootHeight(float worldY, float localY, uint primFlags, uint aux0, uint aux1) {
    float slope = asfloat(aux0);
    if (slope != 0.0) {
        return saturate(slope * worldY + asfloat(aux1));
    }
    bool hanging = (primFlags & TERRAIN_PRIM_WIND_HANGING) != 0u;
    return saturate(hanging ? 1.0 - localY : localY);
}

// Height weight from the root-relative height: a cantilever-like curve — the root stays pinned, the tip
// moves most, and the mid-stem participates (a pure quadratic concentrated the bend in the top block, so
// tall plants read as a rigid stem with only the tip swaying). Leaves only grade slightly toward their top.
float windWeight(float rootHeight, bool leaf) {
    float h = clamp(rootHeight, 0.0, 1.0);
    if (leaf) {
        return 0.65 + 0.35 * h;
    }
    return h * (0.35 + 0.65 * h);
}

// Signed gust value in roughly [-1.0, 1.0]. `xz` is the world-anchored domain (rebased hit XZ plus
// the pushed anchor) so gusts stay pinned to the world across a terrain rebase. Plants ride one slow
// coherent wave with a low spatial frequency (well under one radian per block): every vertex of a blade
// — and of the crossed quad pair — sees nearly the same gust, so the two planes bend as one body instead
// of shearing through each other, and there is no per-vertex flutter to convulse at high wind. Leaves
// keep a faster per-vertex rustle with a tamer vertical phase so a face shimmers without shearing itself.
float windSwing(float2 xz, float y, float t, bool leaf, float2 dir, float2 perp) {
    if (leaf) {
        float broad = sin(dot(xz, dir) * 0.38 + t * 1.15);
        float crossWave = sin(dot(xz, perp) * 0.72 - t * 0.85 + 1.3);
        float flutterPhase = t * 3.6 + dot(xz, perp) * 2.6 + y * 2.7;
        float flutter = sin(flutterPhase) * 0.45
                + sin(flutterPhase * 1.73 + 1.1) * 0.2;
        return 0.55 * broad + 0.35 * crossWave + flutter;
    }
    float broad = sin(dot(xz, dir) * 0.15 + t * 1.15);
    float crossWave = sin(dot(xz, perp) * 0.16 - t * 0.85 + 1.3);
    return 0.62 * broad + 0.38 * crossWave;
}

// World-space sway displacement (blocks) for a foliage point, matching the vertex deformation done on
// the CPU. `normalTilt` is the shading-normal offset applied by closest-hit only.
public float3 windDisplace(float3 rebasedPos, float rootHeight, uint primFlags, float4 windParams,
        float2 anchor, out float3 normalTilt) {
    normalTilt = float3(0.0, 0.0, 0.0);
    float strength = windParams.y;
    if (strength <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }
    bool leaf = (primFlags & TERRAIN_PRIM_WIND_LEAF) != 0u;
    float2 xz = rebasedPos.xz + anchor;
    float t = windParams.x * max(windParams.z, 0.0);
    float2 dir = WIND_DIRECTION;
    float2 perp = float2(-dir.y, dir.x);
    float swing = windSwing(xz, rebasedPos.y, t, leaf, dir, perp);
    float weight = windWeight(rootHeight, leaf);
    float amplitude = strength * weight * (leaf ? WIND_LEAF_AMPLITUDE : WIND_PLANT_AMPLITUDE);
    // Lateral lean along the prevailing wind plus a smaller cross-wind shiver. Strictly one axis with
    // monotonically height-weighted magnitude: no vertical component (an abs(swing) height trade
    // rectified into a regular twice-per-sway bob, which read as pixels moving up/back on their own).
    float3 d = float3(dir.x, 0.0, dir.y) * (swing * amplitude)
            + float3(perp.x, 0.0, perp.y) * (swing * 0.35 * amplitude);
    float tiltAmount = leaf ? 0.22 : 0.30;
    normalTilt = float3(dir.x, 0.0, dir.y) * (swing * tiltAmount * weight);
    return d;
}
