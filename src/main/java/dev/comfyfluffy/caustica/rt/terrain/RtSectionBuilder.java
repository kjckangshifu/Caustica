package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.material.RtMaterialAbi;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrainMesher.PackedSection;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrainMesher.PackedWind;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;

import java.util.Arrays;
import java.util.List;

import static org.lwjgl.vulkan.KHRSynchronization2.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR;
import static org.lwjgl.vulkan.KHRSynchronization2.vkCmdPipelineBarrier2KHR;
import static org.lwjgl.vulkan.VK13.VK_ACCESS_2_SHADER_READ_BIT;
import static org.lwjgl.vulkan.VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT;
import static org.lwjgl.vulkan.VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT;

/** Worker-owned terrain buffer allocation/fill and BLAS preparation. */
final class RtSectionBuilder {
    /** Wind sections keep this many alternating updatable BLAS/vertex slots to stay ahead of the GPU. */
    static final int WIND_RING = 3;

    private static final int AS_INPUT = org.lwjgl.vulkan.KHRAccelerationStructure
            .VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
    private static final int TRANSFER_DST = VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    private static final int STORAGE = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;

    private RtSectionBuilder() {
    }

    /** Upload a non-empty packed section and prepare, but do not record, its main and wind BLAS builds. */
    static PreparedSection prepare(RtContext ctx, PackedSection packed,
                                   RtAccel.OpacityMicromapInput ommInput,
                                   boolean compactBlas,
                                   long key, int sox, int soy, int soz) {
        String label = "terrain section " + sox + "," + soy + "," + soz;
        RtBuffer positions = null;
        RtBuffer indices = null;
        RtBuffer uvs = null;
        RtBuffer material = null;
        RtBuffer upload = null;
        RtAccel.PreparedBlas blas = null;
        PreparedWind wind = null;
        try {
            boolean hasMain = packed.indices().length > 0;
            if (hasMain) {
                RtMaterialAbi.requireTriangleParity(packed.material().length, packed.indices().length);
                int vertCount = packed.positions().length / 3;
                long positionsBytes = (long) packed.positions().length * Float.BYTES;
                long indicesBytes = (long) packed.indices().length * Integer.BYTES;
                long uvsBytes = (long) packed.uvs().length * Float.BYTES;
                long materialBytes = (long) packed.material().length * Float.BYTES;

                positions = ctx.createAsyncBuffer(positionsBytes, AS_INPUT | TRANSFER_DST, false,
                        label + " positions");
                indices = ctx.createAsyncBuffer(indicesBytes, AS_INPUT | TRANSFER_DST, false,
                        label + " indices");
                uvs = ctx.createAsyncBuffer(uvsBytes, STORAGE | TRANSFER_DST, false, label + " uvs");
                material = ctx.createAsyncBuffer(materialBytes, STORAGE | TRANSFER_DST, false, label + " material");
                upload = ctx.createUploadBuffer(positionsBytes + indicesBytes + uvsBytes + materialBytes,
                        label + " upload");

                long cursor = upload.mapped;
                MemoryUtil.memFloatBuffer(cursor, packed.positions().length).put(packed.positions());
                cursor += positionsBytes;
                MemoryUtil.memIntBuffer(cursor, packed.indices().length).put(packed.indices());
                cursor += indicesBytes;
                MemoryUtil.memFloatBuffer(cursor, packed.uvs().length).put(packed.uvs());
                cursor += uvsBytes;
                MemoryUtil.memFloatBuffer(cursor, packed.material().length).put(packed.material());
                upload.flush();

                blas = RtAccel.prepareTerrainBlas(ctx, positions, vertCount, indices,
                        packed.bucketTris(), ommInput, compactBlas, label + " BLAS");
            }
            if (packed.wind() != null) {
                wind = prepareWind(ctx, packed.wind(), label);
            }
            return new PreparedSection(key, positions, indices, uvs, material, upload, blas,
                    packed.triBase(), sox, soy, soz, packed.lights(), wind);
        } catch (Throwable t) {
            destroy(new PreparedSection(key, positions, indices, uvs, material, upload, blas,
                    packed.triBase(), sox, soy, soz, packed.lights(), wind));
            throw t;
        }
    }

    private static PreparedWind prepareWind(RtContext ctx, PackedWind pw, String baseLabel) {
        String label = baseLabel + " wind";
        int vertCount = pw.positions().length / 3;
        long positionsBytes = (long) pw.positions().length * Float.BYTES;
        long indicesBytes = (long) pw.indices().length * Integer.BYTES;
        long uvsBytes = (long) pw.uvs().length * Float.BYTES;
        long materialBytes = (long) pw.material().length * Float.BYTES;
        RtBuffer[] positionBuffers = new RtBuffer[WIND_RING];
        RtAccel[] accels = new RtAccel[WIND_RING];
        RtBuffer[] updateScratch = new RtBuffer[WIND_RING];
        RtAccel.PreparedBlas[] buildOps = new RtAccel.PreparedBlas[WIND_RING];
        RtBuffer indices = null;
        RtBuffer uvs = null;
        RtBuffer material = null;
        RtBuffer upload = null;
        try {
            // Host-visible per-slot vertex buffers: the render thread rewrites active wind sections'
            // positions directly each frame before refitting that slot's BLAS.
            for (int i = 0; i < WIND_RING; i++) {
                RtBuffer pos = ctx.createBuffer(positionsBytes, AS_INPUT, true, label + " positions " + i);
                positionBuffers[i] = pos;
                MemoryUtil.memFloatBuffer(pos.mapped, pw.positions().length).put(pw.positions());
                pos.flush(0L, positionsBytes);
            }
            indices = ctx.createAsyncBuffer(indicesBytes, AS_INPUT | TRANSFER_DST, false, label + " indices");
            uvs = ctx.createAsyncBuffer(uvsBytes, STORAGE | TRANSFER_DST, false, label + " uvs");
            material = ctx.createAsyncBuffer(materialBytes, STORAGE | TRANSFER_DST, false, label + " material");
            upload = ctx.createUploadBuffer(indicesBytes + uvsBytes + materialBytes, label + " upload");
            long cursor = upload.mapped;
            MemoryUtil.memIntBuffer(cursor, pw.indices().length).put(pw.indices());
            cursor += indicesBytes;
            MemoryUtil.memFloatBuffer(cursor, pw.uvs().length).put(pw.uvs());
            cursor += uvsBytes;
            MemoryUtil.memFloatBuffer(cursor, pw.material().length).put(pw.material());
            upload.flush();

            for (int i = 0; i < WIND_RING; i++) {
                RtAccel.UpdatableTerrainBuild ub = RtAccel.prepareUpdatableTerrainBlas(ctx,
                        positionBuffers[i], vertCount, indices, pw.bucketTris(), label + " BLAS " + i);
                buildOps[i] = ub.op();
                accels[i] = ub.accel();
                updateScratch[i] = ub.updateScratch();
            }
            return new PreparedWind(positionBuffers, accels, updateScratch, Arrays.asList(buildOps),
                    indices, uvs, material, upload, pw.bucketTris().clone(), vertCount,
                    pw.indices().length / 3, pw.positions().clone(), pw.vertexFlags().clone(),
                    pw.vertexSlope().clone(), pw.vertexIntercept().clone());
        } catch (Throwable t) {
            PreparedWind partial = new PreparedWind(positionBuffers, accels, updateScratch,
                    Arrays.asList(buildOps), indices, uvs, material, upload, pw.bucketTris().clone(), vertCount,
                    pw.indices().length / 3, null, null, null, null);
            partial.destroy();
            throw t;
        }
    }

    /** Copy the packed staging allocations into device-local section buffers before the BLAS builds. */
    static void recordUpload(VkCommandBuffer cmd, PreparedSection prepared) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack);
            if (prepared.upload != null) {
                long srcOffset = 0L;
                copy(cmd, prepared.upload, prepared.positions, srcOffset, region);
                srcOffset += prepared.positions.size;
                copy(cmd, prepared.upload, prepared.indices, srcOffset, region);
                srcOffset += prepared.indices.size;
                copy(cmd, prepared.upload, prepared.uvs, srcOffset, region);
                srcOffset += prepared.uvs.size;
                copy(cmd, prepared.upload, prepared.material, srcOffset, region);
            }
            if (prepared.wind != null && prepared.wind.upload() != null) {
                PreparedWind w = prepared.wind;
                long srcOffset = 0L;
                copy(cmd, w.upload(), w.indices, srcOffset, region);
                srcOffset += w.indices.size;
                copy(cmd, w.upload(), w.uvs, srcOffset, region);
                srcOffset += w.uvs.size;
                copy(cmd, w.upload(), w.material, srcOffset, region);
            }
            VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack);
            barrier.get(0).sType$Default()
                    .srcStageMask(VK_PIPELINE_STAGE_2_TRANSFER_BIT)
                    .srcAccessMask(VK_ACCESS_2_TRANSFER_WRITE_BIT)
                    .dstStageMask(VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR)
                    .dstAccessMask(VK_ACCESS_2_SHADER_READ_BIT);
            VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(barrier);
            vkCmdPipelineBarrier2KHR(cmd, dependency);
        }
    }

    private static void copy(VkCommandBuffer cmd, RtBuffer upload, RtBuffer destination,
                             long srcOffset, VkBufferCopy.Buffer region) {
        region.get(0).srcOffset(srcOffset).dstOffset(0L).size(destination.size);
        VK10.vkCmdCopyBuffer(cmd, upload.handle, destination.handle, region);
    }

    static void destroy(PreparedSection prepared) {
        List<RtAccel.PreparedBlas> ops = new java.util.ArrayList<>();
        if (prepared.blas != null) {
            ops.add(prepared.blas);
        }
        if (prepared.wind != null) {
            ops.addAll(prepared.wind().buildOps);
        }
        if (!ops.isEmpty()) {
            RtAccel.freeBlasScratch(ops);
        }
        if (prepared.blas != null) {
            prepared.blas.accel.destroy();
        }
        if (prepared.upload != null) {
            prepared.upload.destroy();
        }
        if (prepared.material != null) {
            prepared.material.destroy();
        }
        if (prepared.uvs != null) {
            prepared.uvs.destroy();
        }
        if (prepared.indices != null) {
            prepared.indices.destroy();
        }
        if (prepared.positions != null) {
            prepared.positions.destroy();
        }
        if (prepared.wind != null) {
            prepared.wind.destroy();
        }
    }

    /** Worker-owned wind resources; transient upload/build-scratch fields are released after the build,
     *  while ring buffers and BLAS accesses persist in the published wind section. */
    static final class PreparedWind {
        final RtBuffer[] positionBuffers;
        final RtAccel[] accels;
        final RtBuffer[] updateScratch;
        final List<RtAccel.PreparedBlas> buildOps;
        final RtBuffer indices;
        final RtBuffer uvs;
        final RtBuffer material;
        private RtBuffer upload;
        final int[] bucketTris;
        final int vertCount;
        final int triCount;
        final float[] basePositions;
        final int[] vertexFlags;
        final float[] vertexSlope;
        final float[] vertexIntercept;
        private boolean destroyed;

        PreparedWind(RtBuffer[] positionBuffers, RtAccel[] accels, RtBuffer[] updateScratch,
                     List<RtAccel.PreparedBlas> buildOps, RtBuffer indices, RtBuffer uvs, RtBuffer material,
                     RtBuffer upload, int[] bucketTris, int vertCount, int triCount,
                     float[] basePositions, int[] vertexFlags, float[] vertexSlope, float[] vertexIntercept) {
            this.positionBuffers = positionBuffers;
            this.accels = accels;
            this.updateScratch = updateScratch;
            this.buildOps = buildOps;
            this.indices = indices;
            this.uvs = uvs;
            this.material = material;
            this.upload = upload;
            this.bucketTris = bucketTris;
            this.vertCount = vertCount;
            this.triCount = triCount;
            this.basePositions = basePositions;
            this.vertexFlags = vertexFlags;
            this.vertexSlope = vertexSlope;
            this.vertexIntercept = vertexIntercept;
        }

        synchronized RtBuffer upload() {
            return upload;
        }

        synchronized void releaseUpload() {
            if (upload != null) {
                upload.destroy();
                upload = null;
            }
        }

        synchronized void destroy() {
            if (destroyed) {
                return;
            }
            destroyed = true;
            for (RtAccel accel : accels) {
                if (accel != null) {
                    accel.destroy();
                }
            }
            for (RtBuffer pos : positionBuffers) {
                if (pos != null) {
                    pos.destroy();
                }
            }
            for (RtBuffer scratch : updateScratch) {
                if (scratch != null) {
                    scratch.destroy();
                }
            }
            if (indices != null) indices.destroy();
            if (uvs != null) uvs.destroy();
            if (material != null) material.destroy();
            releaseUpload();
        }
    }

    /** Worker-owned native section state paired with its prepared main and wind BLAS. */
    record PreparedSection(long key, RtBuffer positions, RtBuffer indices, RtBuffer uvs,
                           RtBuffer material, RtBuffer upload, RtAccel.PreparedBlas blas, int[] triBase,
                           int sx, int sy, int sz, float[] lights, PreparedWind wind) {
        void releaseUpload() {
            if (upload != null) {
                upload.destroy();
            }
            if (wind != null) {
                wind.releaseUpload();
            }
        }

        void releaseBuildInputs() {
            if (indices != null) indices.destroy();
            if (positions != null) positions.destroy();
        }

        PreparedSection withBlas(RtAccel.PreparedBlas replacement) {
            return new PreparedSection(key, positions, indices, uvs, material, upload, replacement,
                    triBase, sx, sy, sz, lights, wind);
        }

        List<RtAccel.PreparedBlas> windBuildOps() {
            return wind != null ? wind.buildOps : List.of();
        }
    }
}
