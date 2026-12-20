package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static dev.comfyfluffy.caustica.rt.RtContext.check;

/**
 * Optional self-test for the Nsight Aftermath crash dump pipeline ({@code diagnostics.test-gpu-crash}).
 *
 * <p>Shortly after the RT path starts rendering a world, dispatches {@code gpu_hang.comp} once: a single
 * thread spins in an interlocked-write loop, the GPU watchdog resets the driver (TDR), and our normal
 * device-lost path waits for Aftermath to write {@code caustica-*.nv-gpudmp} + {@code .json}. The session
 * will not survive this. Only run it to verify crash dump collection end to end.
 */
final class AftermathSelfTest {
	private static final String SHADER = "/caustica/shaders/pipelines/diagnostics/gpu_hang.comp.spv";
	/** RT frames to render before triggering, so terrain and pipelines are fully warmed up. */
	private static final long TRIGGER_FRAME = 120L;
	private static boolean attempted;

	private AftermathSelfTest() {
	}

	static void tick(RtContext ctx) {
		if (attempted || !CausticaConfig.Rt.Diagnostics.TEST_GPU_CRASH.value()) {
			return;
		}
		if (RtComposite.frameCounter() < TRIGGER_FRAME) {
			return;
		}
		attempted = true;
		if (!AftermathRuntime.isEnabled()) {
			CausticaMod.LOGGER.warn("diagnostics.test-gpu-crash is set but Nsight Aftermath is not enabled; "
					+ "skipping the deliberate GPU hang");
			return;
		}
		run(ctx);
	}

	private static void run(RtContext ctx) {
		VkDevice vk = ctx.vk();
		long pipeline = 0L;
		long pipelineLayout = 0L;
		long setLayout = 0L;
		long descriptorPool = 0L;
		RtBuffer sink = null;
		boolean dispatched = false;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			byte[] spv = readShader();
			ByteBuffer code = MemoryUtil.memAlloc(spv.length);
			long module;
			try {
				code.put(spv).flip();
				VkShaderModuleCreateInfo smci = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code);
				LongBuffer pModule = stack.mallocLong(1);
				check(VK10.vkCreateShaderModule(vk, smci, null, pModule), "vkCreateShaderModule(gpu_hang)");
				module = pModule.get(0);
			} finally {
				MemoryUtil.memFree(code);
			}

			VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(1, stack);
			bindings.get(0).binding(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
					.descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
			VkDescriptorSetLayoutCreateInfo dslci = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
					.pBindings(bindings);
			LongBuffer pHandle = stack.mallocLong(1);
			check(VK10.vkCreateDescriptorSetLayout(vk, dslci, null, pHandle),
					"vkCreateDescriptorSetLayout(gpu_hang)");
			setLayout = pHandle.get(0);

			VkPipelineLayoutCreateInfo plci = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
					.pSetLayouts(stack.longs(setLayout));
			check(VK10.vkCreatePipelineLayout(vk, plci, null, pHandle), "vkCreatePipelineLayout(gpu_hang)");
			pipelineLayout = pHandle.get(0);

			VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack).sType$Default()
					.stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
			VkComputePipelineCreateInfo.Buffer pci = VkComputePipelineCreateInfo.calloc(1, stack);
			pci.get(0).sType$Default().stage(stage).layout(pipelineLayout);
			check(VK10.vkCreateComputePipelines(vk, VK10.VK_NULL_HANDLE, pci, null, pHandle),
					"vkCreateComputePipelines(gpu_hang)");
			pipeline = pHandle.get(0);
			VK10.vkDestroyShaderModule(vk, module, null);

			sink = ctx.createBuffer(64L, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false,
					"Aftermath self-test hang sink");

			VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(1, stack);
			sizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
			VkDescriptorPoolCreateInfo dpci = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
					.maxSets(1).pPoolSizes(sizes);
			check(VK10.vkCreateDescriptorPool(vk, dpci, null, pHandle),
					"vkCreateDescriptorPool(gpu_hang)");
			descriptorPool = pHandle.get(0);

			VkDescriptorSetAllocateInfo dsai = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
					.descriptorPool(descriptorPool).pSetLayouts(stack.longs(setLayout));
			check(VK10.vkAllocateDescriptorSets(vk, dsai, pHandle), "vkAllocateDescriptorSets(gpu_hang)");
			long descriptorSet = pHandle.get(0);

			VkDescriptorBufferInfo.Buffer bufferInfo = VkDescriptorBufferInfo.calloc(1, stack);
			bufferInfo.get(0).buffer(sink.handle).offset(0L).range(VK10.VK_WHOLE_SIZE);
			VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(1, stack);
			write.get(0).sType$Default().dstSet(descriptorSet).dstBinding(0).descriptorCount(1)
					.descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(bufferInfo);
			VK10.vkUpdateDescriptorSets(vk, write, null);

			CausticaMod.LOGGER.warn("Nsight Aftermath self-test: dispatching a deliberate GPU hang; "
					+ "expect device lost and a .nv-gpudmp in the game directory within a few seconds");
			LongBuffer pSet = stack.longs(descriptorSet);
			long p = pipeline;
			long l = pipelineLayout;
			ctx.submitSync(cmd -> {
				VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, p);
				VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, l, 0, pSet, null);
				VK10.vkCmdDispatch(cmd, 1, 1, 1);
			});
			dispatched = true; // hang did not trigger device loss; clean up below
		} finally {
			if (dispatched) {
				VK10.vkDestroyPipeline(vk, pipeline, null);
				VK10.vkDestroyPipelineLayout(vk, pipelineLayout, null);
				VK10.vkDestroyDescriptorPool(vk, descriptorPool, null);
				VK10.vkDestroyDescriptorSetLayout(vk, setLayout, null);
				if (sink != null) {
					sink.destroy();
				}
			}
		}
	}

	private static byte[] readShader() {
		try (InputStream in = AftermathSelfTest.class.getResourceAsStream(SHADER)) {
			if (in == null) {
				throw new IllegalStateException("missing SPIR-V resource: " + SHADER);
			}
			return in.readAllBytes();
		} catch (Exception e) {
			throw new IllegalStateException("failed to read SPIR-V resource: " + SHADER, e);
		}
	}
}
