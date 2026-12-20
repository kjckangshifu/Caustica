package dev.comfyfluffy.caustica.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.device.GpuDebugOptions;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.RtDeviceBringup;
import dev.comfyfluffy.caustica.rt.RtHdr;
import dev.comfyfluffy.caustica.rt.VulkanDiagnostics;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkPhysicalDeviceDynamicRenderingFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Adds Caustica's device extensions and features to the {@link FeatureSet} Renderpearl passes to
 * {@code VulkanBackend.createDevice}. The backend builds the Vulkan feature pNext chain from this set;
 * adding a feature here enables it in the same {@code vkCreateDevice} call that creates Minecraft's
 * graphics device.
 *
 * <p>FFX resolves {@code vkGetImageMemoryRequirements2KHR} and related entry points through their
 * KHR-suffixed extension names. Per Vulkan, those return NULL unless the corresponding extension was
 * enabled, even though the functionality is core since 1.1.
 */
@Mixin(VulkanBackend.class)
public abstract class VulkanBackendMixin {
	private static final VulkanFeature STORAGE_IMAGE_WRITE_WITHOUT_FORMAT =
			new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderStorageImageWriteWithoutFormat");
	private static final List<VulkanFeature> SDK_SHADER_FEATURES = List.of(
			STORAGE_IMAGE_WRITE_WITHOUT_FORMAT,
			// NRD's pool/output images use small and 10-bit formats (R8/RG8/R16/R10G10B10A2) as storage
			// images and its HLSL-authored SPIR-V uses untyped storage images.
			new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderStorageImageExtendedFormats"),
			new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderStorageImageReadWithoutFormat"),
			new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderInt16"),
			new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderFloat16"));

	private static final List<String> CAUSTICA_WANTED_EXTENSIONS = List.of(
			// Caustica's raster world-overlay pass records with dynamic rendering directly.
			"VK_KHR_dynamic_rendering",
			// FFX (FSR)
			"VK_KHR_get_memory_requirements2",
			"VK_KHR_dedicated_allocation",
			// NGX (DLSS) — NVIDIA-only; skipped on other vendors. (The NGX instance
			// extension VK_KHR_get_physical_device_properties2 needs an instance hook;
			// DLSS relies on it being core/enabled at instance level.)
			"VK_NVX_binary_import",
			"VK_NVX_image_view_handle");

	private static final VulkanFeature DYNAMIC_RENDERING_FEATURE = new VulkanFeature(
			new com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct(
					VkPhysicalDeviceDynamicRenderingFeatures.class),
			"dynamicRendering");

	private static final Set<String> loggedMissingSdkFeatures = new HashSet<>();

	@ModifyArgs(
			method = "createDevice(Ljava/lang/String;ILcom/mojang/renderpearl/api/device/GpuDebugOptions;)Lcom/mojang/renderpearl/api/device/GpuDevice;",
			at = @At(value = "INVOKE",
					target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanBackend;createDevice(Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;)Lorg/lwjgl/vulkan/VkDevice;"))
	private void caustica$augmentDeviceFeatures(Args args) {
		FeatureSet base = args.get(0);
		VulkanPhysicalDevice physicalDevice = args.get(1);
		Set<String> extensions = new HashSet<>(base.extensions());
		Set<VulkanFeature> features = new HashSet<>(base.features());

		for (String extension : CAUSTICA_WANTED_EXTENSIONS) {
			if (extensions.contains(extension)) {
				continue;
			}
			if (physicalDevice.hasDeviceExtension(extension)) {
				extensions.add(extension);
				CausticaMod.LOGGER.info("Enabling device extension {} for the Caustica runtime", extension);
			} else {
				CausticaMod.LOGGER.warn("Device extension {} not supported by {} — upscaling will be unavailable",
						extension, physicalDevice.deviceName());
			}
		}
		VulkanDiagnostics.addDeviceFaultExtension(extensions, physicalDevice);
		RtHdr.addDeviceExtension(extensions, physicalDevice);
		RtDeviceBringup.addExtensions(extensions, physicalDevice);

		if (extensions.contains("VK_KHR_dynamic_rendering")) {
			if (caustica$supportsFeature(physicalDevice, DYNAMIC_RENDERING_FEATURE)) {
				features.add(DYNAMIC_RENDERING_FEATURE);
			} else {
				CausticaMod.LOGGER.warn("Device [{}] lacks dynamicRendering; the raster world overlay is unavailable",
						physicalDevice.deviceName());
			}
		}
		for (VulkanFeature feature : SDK_SHADER_FEATURES) {
			if (caustica$supportsFeature(physicalDevice, feature)) {
				if (features.add(feature)) {
					CausticaMod.LOGGER.info("Enabling Vulkan feature {} for FSR/DLSS SDK shaders", feature.name());
				}
			} else if (loggedMissingSdkFeatures.add(feature.name())) {
				CausticaMod.LOGGER.warn("Device [{}] lacks {}; FSR/DLSS SDK shaders may fail validation",
						physicalDevice.deviceName(), feature.name());
			}
		}

		VulkanDiagnostics.addDeviceFaultFeature(features);
		RtDeviceBringup.addFeatures(features, physicalDevice);
		VulkanDiagnostics.logEnabledExtensions(extensions);
		args.set(0, new FeatureSet(base.name() + " + Caustica", extensions, features));
	}

	private static boolean caustica$supportsFeature(VulkanPhysicalDevice physicalDevice, VulkanFeature feature) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkPhysicalDeviceFeatures2 deviceFeatures = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default();
			feature.struct().findOrCreateStructInPNextChain(deviceFeatures, stack);
			VK12.vkGetPhysicalDeviceFeatures2(physicalDevice.vkPhysicalDevice(), deviceFeatures);
			return feature.get(deviceFeatures);
		}
	}

	/**
	 * Once the RT-augmented device is created, confirm the RT entry points loaded and log the RT/AS limits.
	 * {@code device} is the local assigned just before {@code createVma} runs.
	 */
	@Inject(
			method = "createDevice(Ljava/lang/String;ILcom/mojang/renderpearl/api/device/GpuDebugOptions;)Lcom/mojang/renderpearl/api/device/GpuDevice;",
			at = @At(value = "INVOKE",
					target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanBackend;createVma(Lorg/lwjgl/vulkan/VkDevice;)J"))
	private void caustica$probeRayTracing(String applicationName, int applicationVersion, GpuDebugOptions debugOptions,
			CallbackInfoReturnable<GpuDevice> cir, @Local VkDevice device) {
		VulkanDiagnostics.probe(device);
		RtDeviceBringup.probe(device);
	}

	@Inject(
			method = "createDevice(Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;)Lorg/lwjgl/vulkan/VkDevice;",
			at = @At(value = "INVOKE",
					target = "Lorg/lwjgl/vulkan/VK12;vkCreateDevice(Lorg/lwjgl/vulkan/VkPhysicalDevice;Lorg/lwjgl/vulkan/VkDeviceCreateInfo;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Lorg/lwjgl/PointerBuffer;)I"))
	private static void caustica$augmentDeviceCreateInfo(FeatureSet featureSet, VulkanPhysicalDevice physicalDevice,
			CallbackInfoReturnable<VkDevice> cir, @Local VkDeviceCreateInfo deviceCreateInfo) {
		RtDeviceBringup.reserveComputeQueue(deviceCreateInfo, physicalDevice, MemoryStack.stackGet());
		VulkanDiagnostics.attachNvDiagnosticsConfig(deviceCreateInfo, MemoryStack.stackGet());
	}
}
