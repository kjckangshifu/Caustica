// Flat C ABI for the NUMOS sky/atmosphere/cloud renderer, called from Java through FFM.
// The shim owns the NUMOS Renderer and a Vulkan 1.3 IGpu backed by the game's own
// VkPhysicalDevice/VkDevice, recording every NUMOS compute pass into the VkCommandBuffer the host
// passes per frame. All handles returned are raw Vulkan handles (VkImage, VkImageView, VkBuffer,
// VkSampler) usable directly from the host's Vulkan bindings.
#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef _WIN32
#define NUMOSSHIM_EXPORT __declspec(dllexport)
#else
#define NUMOSSHIM_EXPORT __attribute__((visibility("default")))
#endif

#ifdef __cplusplus
extern "C" {
#endif

typedef struct NumosShim NumosShim;

// One rendered frame. Matrices are column-major, act on column vectors, and describe the host's
// render space (Minecraft world units). view_to_world/projection_to_view are the unjittered
// inverses; jitter_x/jitter_y are the projection jitter in NDC units.
typedef struct NumosShimFrame {
  uint64_t cmd;
  uint64_t frame_index;
  float    delta_seconds;
  uint32_t camera_cut;
  uint32_t world_changed;
  uint32_t interior;
  uint32_t render_width;
  uint32_t render_height;
  uint32_t output_width;
  uint32_t output_height;
  float    camera_pos[3];
  float    camera_forward[3];
  float    world_to_view[16];
  float    view_to_projection[16];
  float    prev_world_to_view[16];
  float    prev_view_to_projection[16];
  float    view_to_world[16];
  float    projection_to_view[16];
  float    near_plane;
  float    jitter_x;
  float    jitter_y;
  uint32_t right_handed;
  float    units_per_meter;
  uint32_t _pad;
  uint64_t opaque_tlas;
} NumosShimFrame;

// Sun/moon/lightning lights NUMOS wants in the host scene.
typedef struct NumosShimLight {
  uint32_t type;      // 0 distant, 1 sphere
  uint32_t active;
  float    direction[3];
  float    half_angle;
  float    position[3];
  float    radius;
  float    radiance[3];
  uint32_t cloud_shadowed;
  uint32_t _pad;
} NumosShimLight;

// Everything the host shaders and light list need from one frame. Texture/buffer fields are raw
// Vulkan handles (0 when absent); args points at numos::AtmosphereArgs for this frame.
typedef struct NumosShimOutputs {
  float    radiance_scale;
  float    lux_per_unit;
  float    ground_level_world_units;
  uint32_t cloud_march_stride;
  uint32_t cloud_composite_active;
  uint32_t ground_level_measured;
  uint32_t args_size;
  uint32_t _pad0;
  const void* args;

  uint64_t transmittance_lut_image, transmittance_lut_view;
  uint64_t multiscattering_lut_image, multiscattering_lut_view;
  uint64_t sky_view_lut_image, sky_view_lut_view;
  uint64_t cloud_sky_transmittance_lut_image, cloud_sky_transmittance_lut_view;
  uint64_t cloud_shadow_map_image, cloud_shadow_map_view;
  uint64_t cloud_secondary_lut_image, cloud_secondary_lut_view;
  uint64_t cloud_render_image, cloud_render_view;
  uint64_t cloud_depth_image, cloud_depth_view;
  uint64_t ap_near_scatter_image, ap_near_scatter_view;
  uint64_t ap_far_scatter_image, ap_far_scatter_view;
  uint64_t ap_far_transmittance_image, ap_far_transmittance_view;
  uint64_t ap_froxel_lighting_image, ap_froxel_lighting_view;
  uint64_t ap_froxel_aux_image, ap_froxel_aux_view;
  uint64_t ap_tile_depth_image, ap_tile_depth_view;

  uint64_t ap_lights_buffer;
  uint64_t ap_lights_size;
  uint64_t ap_light_clusters_buffer;
  uint64_t ap_light_clusters_size;

  uint64_t night_sky_star_cells;
  uint64_t night_sky_stars;
  uint64_t night_sky_milky_way;
  uint64_t night_sky_starlight_low_image, night_sky_starlight_low_view;
  uint64_t night_sky_moon_image, night_sky_moon_view;

  NumosShimLight lights[6];
} NumosShimOutputs;

// Creates the renderer + Vulkan IGpu on an existing device. Returns null on failure; see
// numosshim_last_error(). spirv_dir is a narrow path to the directory holding NUMOS's *.spv.
NUMOSSHIM_EXPORT NumosShim* numosshim_create(uint64_t physical_device, uint64_t device,
                                             const char* spirv_dir, uint32_t frames_in_flight,
                                             int ray_query_supported);
NUMOSSHIM_EXPORT void numosshim_destroy(NumosShim* shim);
NUMOSSHIM_EXPORT const char* numosshim_last_error(void);

// Settings by NUMOS key ("rtx.atmosphere.cloudCoverageMean", ...), config syntax values.
// Returns 1 when the key parsed and was applied, 0 otherwise.
NUMOSSHIM_EXPORT int numosshim_set_setting(NumosShim* shim, const char* key, const char* value);
NUMOSSHIM_EXPORT void numosshim_reset_settings(NumosShim* shim);

// Loads stars.bin / milkyway.bin / starlight_low.bin / moon.bin from the directory. Returns 1 when
// the renderer accepted them.
NUMOSSHIM_EXPORT int numosshim_load_nightsky(NumosShim* shim, const char* directory);

// Registers the host's linear view-Z image (Texture2D<float>, R32F, layout GENERAL) used by the
// screen-space cloud pass and the near-field aerial perspective. Call again whenever the image or
// its size changes.
NUMOSSHIM_EXPORT void numosshim_set_linear_view_z(NumosShim* shim, uint64_t vk_image,
                                                  uint32_t width, uint32_t height);

// Records NUMOS's pre-scene work into frame->cmd. Returns 1 on success.
NUMOSSHIM_EXPORT int numosshim_begin_frame(NumosShim* shim, const NumosShimFrame* frame);
// Records the post-depth screen clouds / near-field aerial perspective. Returns 1 on success.
NUMOSSHIM_EXPORT int numosshim_dispatch_post_depth(NumosShim* shim);
// Ends the NUMOS frame (after dispatch_post_depth).
NUMOSSHIM_EXPORT void numosshim_end_frame(NumosShim* shim);

// Copies the raw NUMOS Camera constant block for the current frame into dst (up to `bytes` bytes).
// Exposed so the host can upload it verbatim into a VkBuffer bound as ConstantBuffer<Camera>.
NUMOSSHIM_EXPORT uint32_t numosshim_camera_size(void);
NUMOSSHIM_EXPORT void numosshim_copy_camera(NumosShim* shim, void* dst, uint32_t bytes);

// Copies the current outputs (valid after begin_frame, extended after dispatch_post_depth).
NUMOSSHIM_EXPORT int numosshim_outputs(NumosShim* shim, NumosShimOutputs* out);
NUMOSSHIM_EXPORT void numosshim_request_lightning(NumosShim* shim);

#ifdef __cplusplus
}
#endif
