// NUMOS host bridge (stage 1): replaces sky misses with NUMOS sky radiance and composites NUMOS's
// screen-space volumetric clouds over the scene, at trace (render) resolution. Runs on the trace
// color after NRD (when active) and before DLSS-RR / DLSS-SR, so the sky and the terrain enter the
// upscaler as one image and the reconstructor resolves silhouettes itself; masking sky pixels at
// display resolution against the upscaled image made the sky boundary slide against terrain.
//
// Color: the scene arrives in ACEScg; NUMOS works in linear BT.709, so scene pixels cross the seam
// once on the way in and once on the way out. NUMOS radiance carries its own scale
// (FrameOutputs::radianceScale, 1 in daylight); its daylight levels already sit in the trace
// target's stored (pre-exposed) luminance domain, so BridgeParams.gain is user brightness divided
// by radianceScale.

// ---- NUMOS host-API globals (names and shapes fixed by numos_host.slangh) ----
layout(binding = 6)  Texture2D            AtmosphereTransmittanceLut;
layout(binding = 7)  Texture2D            AtmosphereMultiscatteringLut;
layout(binding = 8)  Texture2D            AtmosphereSkyViewLut;
layout(binding = 9)  SamplerState         AtmosphereSkyViewSampler;
layout(binding = 10) Texture2D<float4>    AtmosphereCloudSkyTransmittanceLut;
layout(binding = 11) Texture3D<float2>    AtmosphereCloudShadowMap;
layout(binding = 12) SamplerState         AtmosphereCloudNoise3DSampler;
layout(binding = 13) Texture2D<float4>    AtmosphereCloudSecondaryLut;
layout(binding = 14) Texture2DArray       BlueNoise;
layout(binding = 15) StructuredBuffer<uint>    NightSkyStarCells;
layout(binding = 16) StructuredBuffer<float4>  NightSkyStars;
layout(binding = 17) StructuredBuffer<uint>    NightSkyMilkyWay;
layout(binding = 18) Texture2D<float4>    NightSkyStarlightLow;
layout(binding = 19) Texture2D<float4>    NightSkyMoon;

#define ATMOSPHERE_AVAILABLE
#define ATMOSPHERE_TRANSMITTANCE_LUT_AVAILABLE
#define NIGHT_SKY_AVAILABLE

#include "numos/host/numos_host.slangh"

struct BridgeParams
{
  float gain;          // NUMOS radiance -> Caustica scene radiance (user brightness / radianceScale)
  float skyEnable;     // 1: replace sky misses with NUMOS sky
  float cloudEnable;   // 1: composite NUMOS screen clouds
  float missViewZ;     // linearViewZ at or above this is sky
  uint  frameIndex;
  float pad0;
  float pad1;
  float pad2;
};

layout(binding = 0)  Texture2D<float4>       sceneColor;
layout(binding = 1)  Texture2D<float>        linearViewZ;
layout(binding = 2, rgba16f) RWTexture2D<float4> outputImage;
layout(binding = 3)  ConstantBuffer<Camera>  camera;
layout(binding = 4)  ConstantBuffer<AtmosphereArgs> atmosphereArgs;
layout(binding = 5)  ConstantBuffer<BridgeParams> bridge;
layout(binding = 20) Texture3D<float4>       apNearScatter;
layout(binding = 21) Texture2D<float>        apTileDepth;
layout(binding = 22) Texture3D<float4>       apFarScatter;
layout(binding = 23) Texture3D<float4>       apFarTransmittance;
layout(binding = 24) Texture3D<float4>       apFroxelAux;
layout(binding = 25) StructuredBuffer<AerialPerspectiveLight> apLights;
layout(binding = 26) StructuredBuffer<uint>  apLightClusters;
layout(binding = 27) SamplerState            apSampler;
layout(binding = 28) Texture2D<float4>       cloudRender;
layout(binding = 29) Texture2D<float4>       cloudDepth;

// ACEScg (AP1) -> linear BT.709, inverse of the RT transport's BT709_TO_ACESCG matrix.
vec3 acesCgToBt709(vec3 c)
{
  return vec3(dot(c, vec3(1.70505091, -0.62179208, -0.08325886)),
              dot(c, vec3(-0.13025641, 1.14080473, -0.01054832)),
              dot(c, vec3(-0.02400335, -0.12896898, 1.15297234)));
}

vec3 bt709ToAcesCg(vec3 c)
{
  return vec3(dot(c, vec3(0.61309743, 0.33952314, 0.04737945)),
              dot(c, vec3(0.07019372, 0.91635388, 0.01345240)),
              dot(c, vec3(0.02061559, 0.10956977, 0.86981463)));
}

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 tid : SV_DispatchThreadID)
{
  const uint2 pixel = tid.xy;
  uint w, h;
  outputImage.GetDimensions(w, h);
  if (pixel.x >= w || pixel.y >= h)
  {
    return;
  }

  const AtmosphereArgs args = atmosphereArgs;
  const BridgeParams bp = bridge;
  const Camera cam = camera;

  const vec2 uv = cameraPixelCoordinateToScreenUV(cam, ivec2(pixel));
  const CameraDirections ray = cameraScreenUVToDirection(cam, uv, false);
  const float viewZ = linearViewZ.Load(int3(pixel, 0));
  const bool miss = viewZ >= bp.missViewZ;

  vec3 radiance;
  float viewDistance = 0.0f;
  const vec3 scene709 = acesCgToBt709(sceneColor.Load(int3(pixel, 0)).rgb);
  if (miss && bp.skyEnable > 0.5)
  {
    radiance = evalSkyRadiance(ray.worldDirection, args, pixel, bp.frameIndex, /*isZUp=*/false,
                               /*isPrimaryRay=*/true, /*applySkyIndirectScale=*/false,
                               /*skyDisks=*/NUMOS_SKY_DISKS_ALL) * bp.gain;
  }
  else
  {
    radiance = scene709;
    if (!miss)
    {
      viewDistance = viewZ / max(abs(ray.viewDirection.z), 1.0e-6f);
    }
  }

  if (bp.cloudEnable > 0.5)
  {
    vec3 alphaBlend = vec3(0.0f);
    vec3 foreground = vec3(0.0f);
    vec4 cloudOverPixel;
    numosApplyCloudComposite(cam, args, cloudRender, cloudDepth, apFarScatter, apFarTransmittance, apSampler,
                             pixel, miss, viewDistance, 1.0f, vec3(bp.gain), radiance, alphaBlend, false, 0.0f,
                             foreground, 0.0f, /*performedPSR=*/false, cloudOverPixel);
  }

  outputImage[pixel] = float4(bt709ToAcesCg(radiance), 1.0f);
}
