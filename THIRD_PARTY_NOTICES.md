# Third-Party Notices

Caustica's project-owned code is licensed under `LGPL-3.0-or-later`. This file
documents third-party components and license boundaries that are not changed by
Caustica's license.

## NVIDIA DLSS / NGX SDK

Caustica can build and distribute release artifacts that include NVIDIA DLSS/NGX
SDK runtime components, including DLSS Ray Reconstruction and Frame Generation
libraries. These NVIDIA components are proprietary third-party software and are
not licensed under the LGPL.

The NVIDIA SDK components remain subject to the NVIDIA RTX SDKs license:

<https://github.com/NVIDIA/DLSS/blob/main/LICENSE.txt>

The LGPL license grant for Caustica does not grant rights to NVIDIA SDK
components. Redistribution and use of those components must comply with
NVIDIA's license terms.

This software contains source code provided by NVIDIA Corporation.

Bundled NVIDIA SDK runtime libraries may include files matching:

- `caustica/natives/windows-x64/nvngx_dlssd.dll`
- `caustica/natives/windows-x64/nvngx_dlssg.dll`
- `caustica/natives/linux-x64/libnvidia-ngx-dlssd.so*`
- `caustica/natives/linux-x64/libnvidia-ngx-dlssg.so*`

Caustica's `ngxshim` native library is project-owned glue code and follows
Caustica's project license unless otherwise noted.

## NUMOS

Caustica can build and distribute artifacts that embed NUMOS
(<https://github.com/Kim2091/numos-sky>), a physically based sky, atmosphere and volumetric cloud
renderer by Kim2091 (Sparkles) and contributors. NUMOS is licensed under the Apache License,
Version 2.0. Its `NOTICE`, license text and third-party notices are bundled in the mod under
`caustica/numos/` (`NUMOS-LICENSE.txt`, `NUMOS-NOTICE.txt`, `NUMOS-THIRD_PARTY_NOTICES.md`).

Bundled NUMOS artifacts:

- `caustica/natives/<platform>/numosshim.*` (Caustica's glue code; project license, links NUMOS)
- `caustica/numos/spirv/*.spv` (NUMOS compute passes, compiled from its Slang sources)
- `caustica/numos/nightsky/*.bin` (night sky star, Milky Way and Moon catalogues built from public
  astronomical data; credits are in the NUMOS repository's `assets/nightsky/CREDITS.md`)
