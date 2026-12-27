// World-space cloud shadow prepass for Caustica's path tracer. NUMOS bakes its cloud shadow map in
// sun space for the clouds' own lighting; this pass projects that map onto a camera-centred XZ grid
// at the camera's altitude so the path tracer can sample cloud transmittance in world space with a
// single 2D tap for sun NEE, light shafts and fog. It reads the previous frame's NUMOS outputs; the
// one-frame lag is far below the clouds' scale and motion.

#include "numos/lib/atmosphere_common.slangh"

struct CloudShadowMapParams
{
  uint  width;
  uint  height;
  float halfExtent;
  float pad0;
  float centerX;
  float centerY;
  float centerZ;
  float pad1;
};

layout(binding = 0)  ConstantBuffer<AtmosphereArgs>         atmosphereArgs;
layout(binding = 1)  ConstantBuffer<CloudShadowMapParams>  params;
layout(binding = 2)  Texture3D<float2>                      cloudShadowSource;
layout(binding = 3)  SamplerState                           cloudShadowSampler;
layout(binding = 4, r16f) RWTexture2D<float>                outputShadow;

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 tid : SV_DispatchThreadID)
{
  const uint2 pixel = tid.xy;
  const CloudShadowMapParams p = params;
  if (pixel.x >= p.width || pixel.y >= p.height)
  {
    return;
  }
  const float2 uv = (float2(pixel) + 0.5f) / float2(p.width, p.height);
  const float2 offset = (uv - 0.5f) * (2.0f * p.halfExtent);
  const vec3 worldPos = vec3(p.centerX + offset.x, p.centerY, p.centerZ + offset.y);
  const AtmosphereArgs args = atmosphereArgs;
  const float transmittance = sampleCloudGroundShadowFromMap(worldPos, args.sunDirection, args,
                                                             /*isZUp=*/false,
                                                             cloudShadowSource, cloudShadowSampler);
  outputShadow[pixel] = saturate(transmittance);
}
