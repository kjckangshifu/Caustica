// Resamples the render-res linear view-Z guide (R32F) to display resolution for NUMOS's
// dispatchPostDepth and the host composite, turning the guide's sky sentinel (1e6) into NUMOS's
// miss distance. Each display pixel takes the minimum over every render texel that covers it, so a
// display pixel counts as sky only when its whole footprint is sky: the lower-res depth can never
// paint sky radiance onto a terrain silhouette pixel (the old nearest lookup left a flickering,
// blocky sky rim along world silhouettes).
// Compiled with the same scalar-layout NUMOS bridge conventions as main.comp.

struct DepthParams
{
  uint srcWidth;
  uint srcHeight;
  float srcMissViewZ;
  float outMissViewZ;
};

layout(binding = 0) Texture2D<float> srcViewZ;
layout(binding = 1, r32f) RWTexture2D<float> dstViewZ;
layout(binding = 2) ConstantBuffer<DepthParams> params;

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 tid : SV_DispatchThreadID)
{
  const uint2 pixel = tid.xy;
  uint w, h;
  dstViewZ.GetDimensions(w, h);
  if (pixel.x >= w || pixel.y >= h)
  {
    return;
  }
  const DepthParams p = params;
  const float scaleX = float(p.srcWidth) / float(w);
  const float scaleY = float(p.srcHeight) / float(h);
  const int maxX = int(p.srcWidth) - 1;
  const int maxY = int(p.srcHeight) - 1;
  // Render texels whose footprint [i, i + 1) overlaps this display pixel's source span.
  const int x0 = clamp(int(floor(float(pixel.x) * scaleX)), 0, maxX);
  const int x1 = clamp(int(ceil((float(pixel.x) + 1.0f) * scaleX)) - 1, x0, maxX);
  const int y0 = clamp(int(floor(float(pixel.y) * scaleY)), 0, maxY);
  const int y1 = clamp(int(ceil((float(pixel.y) + 1.0f) * scaleY)) - 1, y0, maxY);
  float z = 1.0e30f;
  for (int y = y0; y <= y1; ++y)
  {
    for (int x = x0; x <= x1; ++x)
    {
      z = min(z, srcViewZ.Load(int3(x, y, 0)));
    }
  }
  dstViewZ[pixel] = z >= p.srcMissViewZ ? p.outMissViewZ : z;
}
