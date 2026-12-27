# Caustica

Caustica is an experimental ray-traced renderer for Minecraft 26.4.1's Vulkan
backend. It replaces the vanilla world view with hardware path tracing and
NVIDIA DLSS features while keeping Minecraft's familiar UI and gameplay
intact.

> **This is a feature fork.** It is based on
> [ComfyFluffy/Caustica](https://github.com/ComfyFluffy/Caustica) (`main` at
> `330acd2d`) and is maintained independently: it targets Minecraft `26.4.1`
> and adds a large set of renderer features listed below. It is not a drop-in
> replacement for the upstream mod, and changes are not upstreamed. Licensed
> under the same LGPL-3.0-or-later; all credit for the original renderer
> belongs to the upstream authors.

Caustica is early software. Expect bugs, missing visual cases, and frequent
changes while the renderer is being built.

![Caustica ray-traced Minecraft scene](docs/gallery/2026-12-27_14.43.31.jpg)

## What this fork adds over upstream

- **Minecraft 26.4.1 support** (upstream targets `26.2`)
- **NUMOS sky & volumetric clouds bridge**: the analytic sky is replaced by a
  physically based sky with ray-marched volumetric clouds (optional vendored
  dependency, see [Building](#building-from-source))
- **Cloud shadows**: NUMOS cloud transmittance projected into a world-space
  shadow map that darkens sun/moon light, particles, SSS and light shafts
- **Weather system**: wet surfaces darken and gloss, rain pools into
  reflective puddles, snow settles on upward faces, precipitation thickens fog
  and overcasts clouds/sun, and storms strengthen foliage sway
- **Foliage wind**: real vertex bending on the GPU-mirrored CPU field — whole
  plants lean from their root, leaves rustle, nearby sections refit their BLAS
  every frame
- **Atmosphere rework**: analytic height fog with light shafts (god rays) and
  local-light scattering from torches, lava and other emitters
- **Photographic grade**: contrast, saturation, vignette and split toning
  applied before the look transform
- **LSS effects** (`VK_NV_ray_tracing_linear_swept_spheres`, RTX 50+):
  hardware-intersected rain capsules and snow spheres, the fishing line, and
  emissive flickering lightning bolts that light the scene — all with graceful
  billboard fallback on unsupported GPUs
- **Tabbed video settings**: Image / Atmosphere / Quality / Performance /
  Display pages for every renderer option
- **Full localization**: 11 languages for all renderer options

## Features

- Vulkan hardware path-traced world rendering
- DLSS Ray Reconstruction support
- DLSS Super Resolution after NRD denoising
- DLSS Frame Generation support (experimental) with dynamic multi-frame
  generation
- NRD (REBLUR + SIGMA) denoising on the Super Resolution path
- HDR output
- Dynamic entity rendering in the ray-traced scene, with rigid-reuse BLAS
  caching and per-vertex motion vectors
- Block entities with change-detection rebuilds
- Particles as ray-traced billboards plus the LSS effects above
- RIS next-event estimation for block emitters (torches, lava, ...)
- Block-breaking crack decals in the ray-traced world
- LabPBR-style material support
- OMM (Opacity Micro-Map) + SER (Shader Execution Reordering) optimizations
- NVIDIA Aftermath GPU crash dumps
- ACES 2.0 HDR/SDR output transforms

## Requirements

- **Vulkan graphics backend enabled**
- A GPU and driver with Vulkan ray tracing support
- NVIDIA RTX GPU and supported driver for DLSS features
- An RTX 50-series (Blackwell) GPU for the LSS effects; every other GPU falls
  back to the billboard paths automatically
- HDR-capable display and OS HDR mode for HDR output
- On Linux, an HDR-capable Wayland compositor and a native Wayland session for
  HDR output
- Install a LabPBR resource pack like
  [SPBR](https://modrinth.com/resourcepack/spbr) for better visuals

## Installation

1. Install Fabric Loader (with Fabric API) for Minecraft `26.4.1`.
2. Put the Caustica jar in your Minecraft `mods` folder.
3. Launch the game with the Vulkan graphics backend.
4. Open Video Settings — Caustica's options are organized into the Image,
   Atmosphere, Quality, Performance and Display tabs.

## Building from source

Requirements: JDK 25, the [Vulkan SDK](https://vulkan.lunarg.com/) (`slangc`
and `spirv-val` must be resolvable — set `VULKAN_SDK`), and the NVIDIA SDK
headers via environment variables:

- `DLSS_SDK` — DLSS SDK (>= 310.x) for the NGX integration
- `NRD_SDK` — NRD (>= 4.17) for the denoiser fallback path

Then:

```
gradlew.bat build
```

The jar is written to `build/libs/`. DLSS/NGX runtime libraries are copied
from the SDK at build time and are **not** part of the repository.

### Optional: NUMOS sky & clouds

The volumetric sky lives in a vendored dependency that is intentionally not
part of this repository. To enable it:

1. Clone [NUMOS](https://github.com/NVIDIA-RTX/NUMOS) (or the pinned fork
   recorded in `THIRD_PARTY_NOTICES.md`) into `third_party/numos`.
2. Build its SPIR-V passes and the `numos_shim` native library
   (`native/numos_shim`).

Without `third_party/numos` the build succeeds and simply leaves NUMOS
unavailable at runtime; the analytic sky renders instead.

## Usage Notes

- Caustica is client-side only.
- DLSS Ray Reconstruction and Frame Generation require supported NVIDIA
  hardware and drivers.
- On Linux if Minecraft crashes on startup with stack overflow errors, try
  adding `-Xss2M` to the Java args.
- Frame Generation is experimental and disabled by default.
- HDR output requires an HDR swapchain and a correctly configured HDR display.
- When HDR is enabled on Linux, Caustica selects GLFW's native Wayland backend
  automatically. X11/XWayland surfaces generally do not expose the required
  HDR10/PQ format.
- If Minecraft falls back to OpenGL after a crash, re-enable the Vulkan
  backend before using Caustica again.
- Weather and the LSS effects are configured in-game (Atmosphere tab) or via
  the `config/caustica.toml` sections (`[weather]`, `[wind]`, `[lss]`,
  `[atmosphere]`, `[numos]`, `[grade]`).

## Compatibility

Caustica takes over the world renderer, so other mods that heavily modify
world rendering, shader pipelines, post-processing, or the Vulkan backend may
conflict. UI-only mods are more likely to work.

## Status

Caustica is not a finished renderer yet. Current work focuses on visual
correctness, world coverage, stability, and making the SDR/HDR presentation
paths behave consistently.

## License

Caustica's project-owned source code and documentation are licensed under the
GNU Lesser General Public License v3.0 or later. See [LICENSE.md](LICENSE.md),
[COPYING](COPYING), and [COPYING.LESSER](COPYING.LESSER).

Release artifacts may bundle NVIDIA DLSS/NGX SDK components and NUMOS assets
under their own license terms. See
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## Credits

- [ComfyFluffy/Caustica](https://github.com/ComfyFluffy/Caustica) — the
  original renderer this fork builds on
- [NVIDIA NUMOS](https://github.com/NVIDIA-RTX/NUMOS) — physical sky and
  volumetric cloud renderer
- NVIDIA DLSS (Ray Reconstruction, Super Resolution, Frame Generation), NRD,
  Reflex and Aftermath

## TODO

- [ ] Nether/End sky and weather
- [ ] Precipitation sky-occlusion (no rain indoors)
- [ ] NRD + FSR for non-NVIDIA GPUs
- [ ] ReSTIR
