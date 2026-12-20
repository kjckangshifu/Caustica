# Caustica

Caustica is an experimental ray-traced renderer for Minecraft 26.4.1's Vulkan backend.
It replaces the vanilla world view with hardware ray tracing and NVIDIA DLSS
features while keeping Minecraft's familiar UI and gameplay intact.

Caustica is early software. Expect bugs, missing visual cases, and frequent
changes while the renderer is being built.

![Caustica ray-traced Minecraft scene](docs/gallery/2026-07-09_21.25.14.jpg)

## Links

- [Discord](https://discord.gg/SeWCjyKu2)
- [Modrinth](https://modrinth.com/mod/caustica)
- [CurseForge](https://www.curseforge.com/minecraft/mc-mods/caustica/preview)
- [Gallery](docs/gallery.md)

## Features

- Vulkan hardware path-traced world rendering
- DLSS Ray Reconstruction with selectable quality and render presets
- DLSS Frame Generation support (experimental), including Dynamic Multi Frame Generation
- DLSS Super Resolution fallback when Ray Reconstruction is unavailable or disabled
- NVIDIA Reflex low-latency support
- HDR output
- Dynamic entity rendering in the ray-traced scene
- LabPBR-style material support
- OMM (Opacity Micro-Map) + SER (Shader Execution Reordering) optimizations

## Requirements

- **Vulkan graphics backend enabled**
- A GPU and driver with Vulkan ray tracing support
- NVIDIA RTX GPU and supported driver for DLSS features
- HDR-capable display and OS HDR mode for HDR output
- On Linux, an HDR-capable Wayland compositor and a native Wayland session for HDR output
- Install LabPBR resource pack like [SPBR](https://modrinth.com/resourcepack/spbr) for better visuals

## Installation

1. Install Fabric Loader for Minecraft `26.4.1`.
2. Install Fabric API.
3. Put the Caustica jar in your Minecraft `mods` folder.
4. Launch the game with the Vulkan graphics backend.
5. Open Video Settings to adjust Caustica's renderer options.

## Usage Notes

- Caustica is client-side only.
- DLSS Ray Reconstruction, DLSS Super Resolution, Frame Generation, and Reflex
  require supported NVIDIA hardware and drivers. Frame Generation, Reflex, and
  HDR controls are shown only when the current device or swapchain reports support.
- Runtime options are in Video Settings in the Caustica / ray-tracing section.
  Advanced settings are in `config/caustica.toml` in the game instance directory
  and can also be overridden with `-Dcaustica.*` system properties.
- **DLSS Quality** selects Ultra Performance, Performance, Balanced, Quality, or
  DLAA. **DLSS-RR Preset** selects Default, Preset D, Preset E, or Preset F;
  Default lets the DLSS runtime choose its own preset. While RR is active,
  changing either setting rebuilds the Ray Reconstruction feature, so a brief
  hitch is expected. **DLSS-SR Preset** selects Auto, Preset J, Preset K, Preset
  L, or Preset M for the Super Resolution fallback; Auto lets the DLSS runtime
  choose its per-mode preset (Presets K/L/M in DLSS 310.x), while J, K, L, and
  M apply the chosen preset to every quality mode.
- **DLSS Frame Generation** is experimental. When it is enabled, **Frame
  Generation Multiplier** offers Dynamic MFG and the fixed 2x–6x choices supported
  by the driver. Dynamic MFG aims at a target frame rate: **Dynamic MFG Target**
  auto-follows the display refresh rate or uses the chosen FPS while V-Sync is off
  (with V-Sync on the refresh rate is always used, matching Streamline's native
  Dynamic MFG). Dynamic mode reserves the maximum multiplier up front, so its
  adaptive multiplier changes only adjust the generated frame count per rendered
  frame and never rebuild the swapchain or the DLSS-G feature. The multiplier and
  target controls are disabled while Frame Generation is off (and the target is
  greyed out for fixed multipliers); changing the multiplier through the menu
  reconfigures the swapchain for the new image budget, so a brief hitch is expected.
  The target can also be set with `dynamic-target-fps` under `[frame-generation]`
  (0 = display refresh rate).
- **Denoiser** selects how the path-traced image is denoised: **DLSS Ray
  Reconstruction** (denoise and upscale in one NGX pass), **NVIDIA NRD** (REBLUR
  diffuse + specular and SIGMA primary-sun/moon shadow denoising on the DLSS
  Super Resolution path, with Ray Reconstruction off) or **Off** (no denoising;
  the raw trace is upscaled). It can also be set
  with `mode` under `[denoiser]` in `config/caustica.toml`
  (0 = Ray Reconstruction, 1 = NRD, 2 = Off).
- **DLSS-SR fallback:** when the denoiser is **NVIDIA NRD** or **Off**, or when
  Ray Reconstruction fails, Caustica uses DLSS Super Resolution to upscale the
  path-traced image. It uses the selected DLSS Quality mode and the DLSS-SR
  Preset, not the DLSS-RR Preset. Changing the SR preset rebuilds the Super
  Resolution feature. If DLSS-SR is also unavailable, tracing runs at display
  resolution and the result is linearly upscaled. With **NVIDIA NRD**, the raw
  diffuse/specular trace split is denoised by REBLUR at render resolution before
  the SR upscale, and the primary sun/moon shadow is split out (unshadowed NEE
  term + penumbra ray) and denoised by SIGMA, then multiplied back in the
  composite; both require the bundled NRD runtime and fall back to the raw trace
  if it cannot be loaded. The diffuse channel is demodulated by the primary
  diffuse albedo before denoising and re-modulated afterwards, so REBLUR sees
  irradiance instead of color and coplanar material boundaries keep their edges.
  REBLUR tuning is available under `[nrd]` in `config/caustica.toml`
  (`diffuse-prepass-blur-radius`, `specular-prepass-blur-radius`,
  `max-blur-radius`, `max-accumulated-frames`); the defaults are tighter than
  NRD's generic path-tracing preset because primary direct lighting here is
  deterministic. Manual edits require a restart.
- **Lite Candidate Blending** is an advanced DLSS-G option, off by default. Set
  `lite-candidate-blending = true` under `[frame-generation]` in
  `config/caustica.toml` to trade generated-frame quality for lower cost.
  Manual configuration edits require a restart.
- **NVIDIA Reflex**, **Reflex Low Latency Boost**, and **Reflex Frame Limit** are
  available when the device supports Reflex. Reflex integration includes the
  generated frames presented by DLSS Frame Generation.
- With Frame Generation active, the F3 frame-rate line shows the real and
  generated portions of the displayed frame rate, the MFG mode, and the active
  DLSS, HDR, and Reflex features.
- On Linux if Minecraft crashes on startup with stack overflow errors, try adding `-Xss2M` to the Java args to increase the stack size.
- Use Java args to improve performance. Minecraft Launcher default:
  `-XX:+UseCompactObjectHeaders -XX:+AlwaysPreTouch -XX:+UseStringDeduplication -XX:+UseZGC`
- HDR output requires an HDR swapchain and a correctly configured HDR display.
- On Linux, run the game in a native Wayland session and select SDL's Wayland video driver when needed. X11/XWayland surfaces generally do not expose the required HDR10/PQ format.
- **GPU crash dumps:** on a Vulkan device loss, Caustica writes Nsight Aftermath
  dumps (`caustica-*.nv-gpudmp` plus a decoded `caustica-*.json` summary) to the
  game directory; open the `.nv-gpudmp` in Nsight Graphics. This is controlled by
  `diagnostics.gpu-crash-dumps` (default `true`). For deeper dumps (resource
  tracking, automatic checkpoints, shader debug info, shader error reporting),
  enable `diagnostics.heavy-crash-diagnostics`; it is much slower and meant only
  for chasing a live crash. Setting `diagnostics.test-gpu-crash = true` makes
  Caustica deliberately hang the GPU once shortly after a world loads to verify
  the crash dump pipeline (the session will not survive; turn it back off after).
- If Minecraft falls back to OpenGL after a crash, re-enable the Vulkan backend
  before using Caustica again.
- When ray tracing is enabled, Caustica uses the Vulkan presentation surface;
  Minecraft's "Prefer DXGI Present" option is bypassed because HDR, Frame
  Generation and Reflex are integrated with that presentation path.

## Compatibility

Caustica takes over the world renderer, so other mods that heavily modify world
rendering, shader pipelines, post-processing, or the Vulkan backend may conflict.
UI-only mods are more likely to work.

## Status

Caustica is not a finished renderer yet. Current work focuses on visual
correctness, world coverage, stability, and making the SDR/HDR presentation
paths behave consistently.

## License

Caustica's project-owned source code and documentation are licensed under the
GNU Lesser General Public License v3.0 or later. See [LICENSE.md](LICENSE.md),
[COPYING](COPYING), and [COPYING.LESSER](COPYING.LESSER).

Release artifacts may bundle NVIDIA DLSS/NGX SDK components under NVIDIA's own
license terms. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## TODO List

- [ ] Nether/End sky, weather, volumetric fog/clouds
- [ ] NRD + FSR for non-NVIDIA GPUs
- [ ] LOD
- [ ] ReSTIR
