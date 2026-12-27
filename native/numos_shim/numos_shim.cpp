#include "numos_shim.h"

#include <cstring>
#include <exception>
#include <fstream>
#include <iterator>
#include <memory>
#include <string>
#include <string_view>
#include <vector>

#include <vulkan/vulkan.h>

#include "numos/gpu.h"
#include "numos/renderer.h"
#include "numos/settings.h"
#include "numos/shaders.h"
#include "numos_vulkan.h"

struct NumosShim {
  std::unique_ptr<numos::vulkan::VulkanGpu> gpu;
  std::unique_ptr<numos::Renderer> renderer;
  numos::Settings settings;
  bool settingsDirty = true;
  uint64_t linearViewZImage = 0;
  numos::GpuHandle linearViewZ = 0;
  uint32_t linearViewZWidth = 0;
  uint32_t linearViewZHeight = 0;
  bool frameOpen = false;
  std::vector<unsigned char> cameraBytes;
};

namespace {

std::string g_lastError;

template <typename Fn>
int guarded(Fn&& fn) {
  try {
    return fn();
  } catch (const std::exception& e) {
    g_lastError = e.what();
    return 0;
  } catch (...) {
    g_lastError = "unknown NUMOS shim error";
    return 0;
  }
}

bool readFile(const std::string& path, std::vector<unsigned char>& out) {
  std::ifstream f(path, std::ios::binary);
  if (!f) {
    return false;
  }
  out.assign(std::istreambuf_iterator<char>(f), std::istreambuf_iterator<char>());
  return !out.empty();
}

void writeTexture(NumosShim* shim, numos::GpuHandle handle, uint64_t* image, uint64_t* view) {
  if (handle == 0) {
    *image = 0;
    *view = 0;
    return;
  }
  *image = static_cast<uint64_t>(reinterpret_cast<uintptr_t>(shim->gpu->image(handle)));
  *view = static_cast<uint64_t>(reinterpret_cast<uintptr_t>(shim->gpu->view(handle)));
}

uint64_t writeBuffer(NumosShim* shim, numos::GpuHandle handle) {
  return handle == 0 ? 0 : static_cast<uint64_t>(reinterpret_cast<uintptr_t>(shim->gpu->buffer(handle)));
}

} // namespace

extern "C" {

const char* numosshim_last_error(void) {
  return g_lastError.c_str();
}

NumosShim* numosshim_create(uint64_t physical_device, uint64_t device, const char* spirv_dir,
                            uint32_t frames_in_flight, int ray_query_supported) {
  try {
    auto shim = std::make_unique<NumosShim>();
    numos::vulkan::VulkanGpuCreateInfo info;
    info.physicalDevice = reinterpret_cast<VkPhysicalDevice>(static_cast<uintptr_t>(physical_device));
    info.device = reinterpret_cast<VkDevice>(static_cast<uintptr_t>(device));
    info.spirvDirectory = spirv_dir != nullptr ? spirv_dir : "";
    info.framesInFlight = frames_in_flight > 0 ? frames_in_flight : 4u;
    info.rayQuerySupported = ray_query_supported != 0;
    shim->gpu = std::make_unique<numos::vulkan::VulkanGpu>(info);
    shim->renderer = std::make_unique<numos::Renderer>();
    shim->renderer->setSettings(shim->settings);
    g_lastError.clear();
    return shim.release();
  } catch (const std::exception& e) {
    g_lastError = e.what();
    return nullptr;
  } catch (...) {
    g_lastError = "unknown error creating NUMOS shim";
    return nullptr;
  }
}

void numosshim_destroy(NumosShim* shim) {
  if (shim == nullptr) {
    return;
  }
  try {
    if (shim->renderer && shim->gpu) {
      shim->renderer->releaseGpuResources(*shim->gpu);
    }
  } catch (...) {
    // The device may already be gone; the process is tearing down either way.
  }
  delete shim;
}

int numosshim_set_setting(NumosShim* shim, const char* key, const char* value) {
  return guarded([&]() {
    if (shim == nullptr || key == nullptr || value == nullptr) {
      return 0;
    }
    if (!numos::setSetting(shim->settings, std::string_view(key), std::string_view(value))) {
      g_lastError = std::string("NUMOS rejected setting ") + key + " = " + value;
      return 0;
    }
    shim->settingsDirty = true;
    return 1;
  });
}

void numosshim_reset_settings(NumosShim* shim) {
  if (shim == nullptr) {
    return;
  }
  shim->settings = numos::Settings{};
  shim->settingsDirty = true;
}

int numosshim_load_nightsky(NumosShim* shim, const char* directory) {
  return guarded([&]() {
    if (shim == nullptr || directory == nullptr) {
      return 0;
    }
    const std::string dir = directory;
    std::vector<unsigned char> stars, milkyWay, starlightLow, moon;
    readFile(dir + "/stars.bin", stars);
    readFile(dir + "/milkyway.bin", milkyWay);
    readFile(dir + "/starlight_low.bin", starlightLow);
    readFile(dir + "/moon.bin", moon);
    numos::NightSkyAssets assets;
    assets.stars = stars.empty() ? nullptr : stars.data();
    assets.starsSize = stars.size();
    assets.milkyWay = milkyWay.empty() ? nullptr : milkyWay.data();
    assets.milkyWaySize = milkyWay.size();
    assets.starlightLow = starlightLow.empty() ? nullptr : starlightLow.data();
    assets.starlightLowSize = starlightLow.size();
    assets.moon = moon.empty() ? nullptr : moon.data();
    assets.moonSize = moon.size();
    return shim->renderer->setNightSkyAssets(assets) ? 1 : 0;
  });
}

void numosshim_set_linear_view_z(NumosShim* shim, uint64_t vk_image, uint32_t width, uint32_t height) {
  if (shim == nullptr || vk_image == 0 || width == 0 || height == 0) {
    return;
  }
  if (shim->linearViewZImage == vk_image && shim->linearViewZWidth == width
      && shim->linearViewZHeight == height && shim->linearViewZ != 0) {
    return;
  }
  numos::TextureDesc desc;
  desc.type = numos::TextureType::Tex2D;
  desc.format = numos::Format::R32Float;
  desc.width = width;
  desc.height = height;
  desc.depth = 1;
  desc.mipLevels = 1;
  desc.debugName = "caustica linear view z";
  shim->linearViewZ = shim->gpu->importTexture(
      reinterpret_cast<VkImage>(static_cast<uintptr_t>(vk_image)), desc);
  shim->linearViewZImage = vk_image;
  shim->linearViewZWidth = width;
  shim->linearViewZHeight = height;
}

int numosshim_begin_frame(NumosShim* shim, const NumosShimFrame* frame) {
  return guarded([&]() {
    if (shim == nullptr || frame == nullptr || frame->cmd == 0 || shim->frameOpen) {
      return 0;
    }
    numos::FrameInputs in;
    in.frameIndex = static_cast<uint32_t>(frame->frame_index);
    in.deltaSeconds = frame->delta_seconds;
    in.cameraCut = frame->camera_cut != 0;
    in.worldChanged = frame->world_changed != 0;
    in.interior = frame->interior != 0;
    in.renderWidth = frame->render_width;
    in.renderHeight = frame->render_height;
    in.outputWidth = frame->output_width != 0 ? frame->output_width : frame->render_width;
    in.outputHeight = frame->output_height != 0 ? frame->output_height : frame->render_height;
    const numos::Camera cam = numos::makeCamera(
        frame->world_to_view, frame->view_to_projection,
        frame->prev_world_to_view, frame->prev_view_to_projection,
        frame->jitter_x, frame->jitter_y, frame->render_width, frame->render_height,
        frame->near_plane, frame->right_handed != 0);
    std::memcpy(&in.camera, &cam, sizeof(cam));
    shim->cameraBytes.assign(reinterpret_cast<const unsigned char*>(&cam),
                             reinterpret_cast<const unsigned char*>(&cam) + sizeof(cam));
    std::memcpy(in.viewToWorld, &cam.viewToWorld, 16 * sizeof(float));
    std::memcpy(in.projectionToView, &cam.projectionToView, 16 * sizeof(float));
    in.cameraPosition = numos::Vector3(frame->camera_pos[0], frame->camera_pos[1], frame->camera_pos[2]);
    in.cameraPositionGame = in.cameraPosition;
    in.cameraForward = numos::Vector3(frame->camera_forward[0], frame->camera_forward[1], frame->camera_forward[2]);
    in.zUp = false;
    in.hostUnitsPerMeter = frame->units_per_meter > 0.0f ? frame->units_per_meter : 1.0f;
    in.hasWorldOrigin = false;
    in.opaqueTlas = frame->opaque_tlas;
    if (shim->settingsDirty) {
      shim->renderer->setSettings(shim->settings);
      shim->settingsDirty = false;
    }
    auto cmd = reinterpret_cast<VkCommandBuffer>(static_cast<uintptr_t>(frame->cmd));
    shim->gpu->beginFrame(cmd, frame->frame_index);
    shim->renderer->beginFrame(*shim->gpu, in);
    shim->frameOpen = true;
    return 1;
  });
}

int numosshim_dispatch_post_depth(NumosShim* shim) {
  return guarded([&]() {
    if (shim == nullptr || !shim->frameOpen) {
      return 0;
    }
    shim->renderer->dispatchPostDepth(*shim->gpu, shim->linearViewZ, 1.0e30f);
    return 1;
  });
}

void numosshim_end_frame(NumosShim* shim) {
  if (shim == nullptr || !shim->frameOpen) {
    return;
  }
  shim->gpu->endFrame();
  shim->frameOpen = false;
}

void numosshim_request_lightning(NumosShim* shim) {
  (void)shim;
  numos::Renderer::requestLightningStrike();
}

uint32_t numosshim_camera_size(void) {
  return static_cast<uint32_t>(sizeof(numos::Camera));
}

void numosshim_copy_camera(NumosShim* shim, void* dst, uint32_t bytes) {
  if (shim == nullptr || dst == nullptr) {
    return;
  }
  const uint32_t n = static_cast<uint32_t>(shim->cameraBytes.size() < bytes ? shim->cameraBytes.size() : bytes);
  if (n > 0) {
    std::memcpy(dst, shim->cameraBytes.data(), n);
  }
}

int numosshim_outputs(NumosShim* shim, NumosShimOutputs* out) {
  return guarded([&]() {
    if (shim == nullptr || out == nullptr || shim->renderer == nullptr) {
      return 0;
    }
    std::memset(out, 0, sizeof(*out));
    const numos::FrameOutputs& o = shim->renderer->outputs();
    out->radiance_scale = o.radianceScale;
    out->lux_per_unit = o.luxPerUnit;
    out->ground_level_world_units = o.groundLevelWorldUnits;
    out->cloud_march_stride = o.cloudMarchStride;
    out->cloud_composite_active = o.cloudCompositeActive ? 1u : 0u;
    out->ground_level_measured = o.groundLevelMeasured ? 1u : 0u;
    out->args_size = static_cast<uint32_t>(sizeof(o.args));
    out->args = &o.args;
    writeTexture(shim, o.transmittanceLut, &out->transmittance_lut_image, &out->transmittance_lut_view);
    writeTexture(shim, o.multiscatteringLut, &out->multiscattering_lut_image, &out->multiscattering_lut_view);
    writeTexture(shim, o.skyViewLut, &out->sky_view_lut_image, &out->sky_view_lut_view);
    writeTexture(shim, o.cloudSkyTransmittanceLut, &out->cloud_sky_transmittance_lut_image, &out->cloud_sky_transmittance_lut_view);
    writeTexture(shim, o.cloudShadowMap, &out->cloud_shadow_map_image, &out->cloud_shadow_map_view);
    writeTexture(shim, o.cloudSecondaryLut, &out->cloud_secondary_lut_image, &out->cloud_secondary_lut_view);
    writeTexture(shim, o.cloudRender, &out->cloud_render_image, &out->cloud_render_view);
    writeTexture(shim, o.cloudDepth, &out->cloud_depth_image, &out->cloud_depth_view);
    writeTexture(shim, o.apNearScatter, &out->ap_near_scatter_image, &out->ap_near_scatter_view);
    writeTexture(shim, o.apFarScatter, &out->ap_far_scatter_image, &out->ap_far_scatter_view);
    writeTexture(shim, o.apFarTransmittance, &out->ap_far_transmittance_image, &out->ap_far_transmittance_view);
    writeTexture(shim, o.apFroxelLighting, &out->ap_froxel_lighting_image, &out->ap_froxel_lighting_view);
    writeTexture(shim, o.apFroxelAux, &out->ap_froxel_aux_image, &out->ap_froxel_aux_view);
    writeTexture(shim, o.apTileDepth, &out->ap_tile_depth_image, &out->ap_tile_depth_view);
    out->ap_lights_buffer = writeBuffer(shim, o.apLights);
    out->ap_light_clusters_buffer = writeBuffer(shim, o.apLightClusters);
    out->night_sky_star_cells = writeBuffer(shim, o.nightSkyStarCells);
    out->night_sky_stars = writeBuffer(shim, o.nightSkyStars);
    out->night_sky_milky_way = writeBuffer(shim, o.nightSkyMilkyWay);
    writeTexture(shim, o.nightSkyStarlightLow, &out->night_sky_starlight_low_image, &out->night_sky_starlight_low_view);
    writeTexture(shim, o.nightSkyMoon, &out->night_sky_moon_image, &out->night_sky_moon_view);
    constexpr uint32_t kLightCount = 2u + numos::kMaxMoons;
    for (uint32_t i = 0; i < kLightCount && i < 6; ++i) {
      const numos::EmittedLight& l = o.lights[i];
      NumosShimLight& d = out->lights[i];
      d.type = l.type == numos::EmittedLight::Type::Sphere ? 1u : 0u;
      d.active = l.active ? 1u : 0u;
      d.direction[0] = l.direction.x; d.direction[1] = l.direction.y; d.direction[2] = l.direction.z;
      d.half_angle = l.halfAngle;
      d.position[0] = l.position.x; d.position[1] = l.position.y; d.position[2] = l.position.z;
      d.radius = l.radius;
      d.radiance[0] = l.radiance.x; d.radiance[1] = l.radiance.y; d.radiance[2] = l.radiance.z;
      d.cloud_shadowed = l.cloudShadowed ? 1u : 0u;
    }
    return 1;
  });
}

} // extern "C"
