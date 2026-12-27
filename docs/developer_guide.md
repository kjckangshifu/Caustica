# Developer Guide

## Windows

1. Install the Vulkan SDK from <https://vulkan.lunarg.com/sdk/home>.
   The installer sets `VULKAN_SDK` automatically.
2. Download the DLSS SDK from <https://github.com/NVIDIA/DLSS/releases>.
   Extract it, then set `DLSS_SDK` to the folder you extracted.

   To set it permanently for your Windows user account, run PowerShell with:

   ```powershell
   [Environment]::SetEnvironmentVariable("DLSS_SDK", "C:\path\to\dlss-sdk", "User")
   ```

   Restart your terminal after setting it. To set it only for the current
   PowerShell session, use:

   ```powershell
   $env:DLSS_SDK = "C:\path\to\dlss-sdk"
   ```

   The NRD runtime (`NRD_SDK`) and Nsight Aftermath SDK (`AFTERMATH_SDK`) are
   optional: when set, `bundleNrdNative` / `bundleAftermathNative` bundle the
   DLLs into the jar; when unset the build still succeeds and the corresponding
   runtime feature stays disabled.

   NUMOS is vendored under `third_party/numos`. Its shaders must be compiled to
   `third_party/numos/build/spirv` (see `third_party/numos/README.md`, Python
   `tools/build_shaders.py`) and the NUMOS native shim must be built into
   `build/native/numos_shim/release`; otherwise `bundleNumosAssets` warns and
   the mod falls back to Caustica's analytic sky.

3. Configure and build the native shims:

```powershell
cmake -S native/ngx_shim -B build/cmake/ngx_shim/release -DCMAKE_BUILD_TYPE=Release
cmake --build build/cmake/ngx_shim/release --config Release
cmake -S native/numos_shim -B build/cmake/numos_shim/release -DCMAKE_BUILD_TYPE=Release
cmake --build build/cmake/numos_shim/release --config Release
```

4. Run the client:

```powershell
$env:JAVA_TOOL_OPTIONS = "-Xmx8G -XX:+UseCompactObjectHeaders -XX:+AlwaysPreTouch -XX:+UseStringDeduplication -XX:+UseZGC"
.\gradlew.bat runClient --args="--renderDebugLabels --graphicsBackend VULKAN"
```

## Linux

Set `DLSS_SDK` and `VULKAN_SDK` before configuring CMake:

```bash
export DLSS_SDK=/path/to/dlss-sdk
export VULKAN_SDK=/path/to/vulkan-sdk
```

`DLSS_SDK` must contain the NGX headers and static library, plus the DLSS runtime
libraries for the target platform: `nvngx_dlss.dll`, `nvngx_dlssd.dll`, and
`nvngx_dlssg.dll` on Windows, or the corresponding
`libnvidia-ngx-dlss*.so*` files on Linux. Caustica bundles all three for Ray
Reconstruction, DLSS Super Resolution fallback, and Frame Generation.
`VULKAN_SDK` must contain Vulkan headers. `NRD_SDK` and `AFTERMATH_SDK` are
optional, like on Windows.

Then configure and build the native shims:

```bash
cmake -S native/ngx_shim -B build/cmake/ngx_shim/release -DCMAKE_BUILD_TYPE=Release
cmake --build build/cmake/ngx_shim/release
cmake -S native/numos_shim -B build/cmake/numos_shim/release -DCMAKE_BUILD_TYPE=Release
cmake --build build/cmake/numos_shim/release
```

On NixOS, enter the development shell from `flake.nix` instead of setting up
the toolchain by hand:

```bash
nix develop
cmake -S native/ngx_shim -B build/cmake/ngx_shim/release -DCMAKE_BUILD_TYPE=Release
cmake --build build/cmake/ngx_shim/release
```

## Native Bundling

Gradle bundles NGX natives for the current host platform by default:

```bash
./gradlew build
```

Release builds that already have both platform shims available can request a
cross-platform native bundle:

```bash
./gradlew build -PngxPlatforms=windows-x64,linux-x64
```

Run the Vulkan RT/DLSS-RR client with:

```bash
JAVA_TOOL_OPTIONS='-Xmx8G -XX:+UseCompactObjectHeaders -XX:+AlwaysPreTouch -XX:+UseStringDeduplication -XX:+UseZGC' nvidia-offload ./gradlew runClient --args='--renderDebugLabels --graphicsBackend VULKAN'
```
