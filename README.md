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
  hitch is expected.
- **DLSS Frame Generation** is experimental. When it is enabled, **Frame
  Generation Multiplier** offers Dynamic MFG and the fixed 2x–6x choices supported
  by the driver. Dynamic MFG automatically targets the display refresh rate. The
  multiplier control is disabled while Frame Generation is off; changing the
  multiplier reconfigures the swapchain for the new image budget, so a brief hitch
  is expected.
- **DLSS-SR fallback:** if Ray Reconstruction is disabled
  (`dlss-rr.enabled = false`) or fails, Caustica uses DLSS Super Resolution to
  upscale the path-traced image. It uses the selected DLSS Quality mode, but not
  the DLSS-RR Preset. If DLSS-SR is also unavailable, tracing runs at display
  resolution and the result is linearly upscaled. The SR path has no ray
  reconstruction denoiser, so it is noisier than the RR path.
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
