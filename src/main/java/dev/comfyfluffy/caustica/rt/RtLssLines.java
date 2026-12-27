package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor.TrackedGraphicsUse;
import dev.comfyfluffy.caustica.rt.entity.RtEntities;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.List;

/**
 * Ray-traced fishing line: a dynamic consumer of {@code VK_NV_ray_tracing_linear_swept_spheres}
 * beyond precipitation. The line is one capsule LSS primitive stretched between the rod tip and the
 * bobber anchor, hardware-intersected directly — vanilla draws it as a flat quad that vanishes when
 * viewed edge-on, while a capsule is visible from every angle. Leads were tried on the same path and
 * removed again: a straight rigid capsule cannot reproduce the vanilla rope's sagging curve and reads
 * as a stiff bar (a revisit would need multi-segment curve fitting).
 *
 * <p>The pool follows the same ring-slot pattern as {@link RtPrecipitation}: {@value #RING} slots,
 * each with host-visible vertex/radius buffers and a persistent ALLOW_UPDATE BLAS plus update scratch.
 * Every frame the caller hands over the segment captured from the fishing hook's render state
 * ({@code lineOriginOffset}, world frame); the current slot is rewritten (guarded by its graphics-use
 * token), flushed, and refit in place, and the TLAS gets one primary-only identity-transform instance.
 * Slots are created lazily on the first frame with a segment and kept until {@link #destroy()}
 * (device idle). Unused capacity is degenerate primitives (both radii 0, finite coordinates) — never
 * NaN, so the active/inactive state never changes across an UPDATE.
 */
public final class RtLssLines {
    private static final int RING = 3;
    private static final int CAPACITY = 16;
    private static final int AS_INPUT = org.lwjgl.vulkan.KHRAccelerationStructure
            .VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
    /** Primary-ray-only, matching the particle/precipitation instances. */
    private static final int PRIMARY_MASK = 0x02;
    private static final float[] IDENTITY = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0};
    /** Capsule radius (blocks) for rope and fishing line. */
    private static final float LINE_RADIUS = 0.02f;

    /** Whether the LSS line path is active on this device/config (entity capture then collects segments). */
    public static boolean active() {
        return CausticaConfig.Rt.Lss.ENABLED.value() && RtDeviceBringup.lssEnabled();
    }

    /** BLAS ops to record and TLAS instances to merge for one frame; {@code EMPTY} when idle. */
    public record Frame(List<RtAccel.PreparedBlas> blasOps, List<RtAccel.Instance> instances) {
        public static final Frame EMPTY = new Frame(List.of(), List.of());
    }

    private static final class Slot {
        final RtBuffer vertices;      // host-visible float3[2N]: segment endpoints
        final RtBuffer radii;         // host-visible float[2N]
        final RtAccel accel;
        final RtBuffer buildScratch;  // retained with the pool (see RtAccel.UpdatableLssBuild)
        final RtBuffer updateScratch;
        final RtAccel.PreparedBlas buildOp;
        final TrackedGraphicsUse graphicsUse = new TrackedGraphicsUse();
        boolean built;

        Slot(RtBuffer vertices, RtBuffer radii, RtAccel accel, RtBuffer buildScratch,
             RtBuffer updateScratch, RtAccel.PreparedBlas buildOp) {
            this.vertices = vertices;
            this.radii = radii;
            this.accel = accel;
            this.buildScratch = buildScratch;
            this.updateScratch = updateScratch;
            this.buildOp = buildOp;
        }
    }

    private Slot[] slots;
    private int cursor;
    private final List<Slot> pendingUse = new ArrayList<>(RING);

    /**
     * Write this frame's segments (world space) into the next ring slot and return its refit (or, on
     * the first frames, initial BUILD) op plus the TLAS instance. Returns {@link Frame#EMPTY} when
     * there are no segments; the previous frame's instance simply drops out of the per-frame TLAS.
     */
    public Frame update(RtContext ctx, RtGpuExecutor.GraphicsUse graphicsUse,
                        RtGpuExecutor.GraphicsUseWaiter waiter, List<float[]> segments,
                        int rbx, int rby, int rbz) {
        if (segments == null || segments.isEmpty()) {
            return Frame.EMPTY;
        }
        if (slots == null) {
            ensureSlots(ctx);
        }
        cursor = (cursor + 1) % RING;
        Slot slot = slots[cursor];
        // Complete the slot's prior graphics use before rewriting its buffers or refitting its AS:
        // the previous frame's trace may still be reading both.
        waiter.await(slot.graphicsUse);
        writeSlot(slot, segments, rbx, rby, rbz);

        List<RtAccel.PreparedBlas> ops = new ArrayList<>(RING);
        pendingUse.clear();
        for (Slot s : slots) {
            if (!s.built) {
                // First use: record every slot's initial BUILD (the cursor slot reads the segments
                // just written; the others still hold their degenerate initial contents and are only
                // referenced once their turn comes around).
                ops.add(s.buildOp);
                s.built = true;
                pendingUse.add(s);
            }
        }
        if (ops.isEmpty()) {
            ops.add(RtAccel.refitLssUpdate(slot.accel, slot.updateScratch, slot.vertices.deviceAddress,
                    slot.radii.deviceAddress, CAPACITY, "lss lines BLAS refit"));
            pendingUse.add(slot);
        }
        RtAccel.Instance instance = new RtAccel.Instance(IDENTITY, slot.accel.deviceAddress,
                RtEntities.PARTICLE_BIT | RtEntities.LSS_LINE_BIT, PRIMARY_MASK,
                RtAccel.SBT_ENTITY_OFFSET + RtAccel.ENTITY_BUCKET_ANY_HIT);
        RtFrameStats.FRAME.count("lssLines", Math.min(segments.size(), CAPACITY));
        return new Frame(ops, List.of(instance));
    }

    /** Associate the slots whose BLAS ops were recorded for the current frame with its completion. */
    public void markGraphicsUse(RtGpuExecutor.GraphicsUse graphicsUse) {
        for (Slot slot : pendingUse) {
            slot.graphicsUse.mark(graphicsUse);
        }
        pendingUse.clear();
    }

    /** Free every slot. Teardown-only — the caller guarantees the device is idle. */
    public void destroy() {
        if (slots == null) {
            return;
        }
        for (Slot slot : slots) {
            slot.accel.destroy();
            slot.buildScratch.destroy();
            slot.updateScratch.destroy();
            slot.vertices.destroy();
            slot.radii.destroy();
        }
        slots = null;
    }

    private void ensureSlots(RtContext ctx) {
        Slot[] created = new Slot[RING];
        try {
            for (int i = 0; i < RING; i++) {
                RtBuffer vertices = ctx.createBuffer((long) CAPACITY * 6 * Float.BYTES, AS_INPUT, true,
                        "lss lines vertices " + i);
                RtBuffer radii = ctx.createBuffer((long) CAPACITY * 2 * Float.BYTES, AS_INPUT, true,
                        "lss lines radii " + i);
                // Zero every slot's buffers up front: the first frame records BUILD ops for ALL slots,
                // and only the cursor slot has been rewritten by then. VMA may recycle a previously
                // freed allocation containing stale garbage, and a negative radius violates
                // VUID-radiusData-10426 (undefined behavior — observed as a device IP fault when
                // casting a fishing rod). All-zero radii are valid degenerate primitives.
                MemoryUtil.memSet(vertices.mapped, 0, vertices.size);
                MemoryUtil.memSet(radii.mapped, 0, radii.size);
                vertices.flush();
                radii.flush();
                RtAccel.UpdatableLssBuild build = RtAccel.prepareUpdatableLssBlas(ctx,
                        vertices.deviceAddress, radii.deviceAddress, CAPACITY, "lss lines BLAS " + i);
                created[i] = new Slot(vertices, radii, build.accel(), build.buildScratch(),
                        build.updateScratch(), build.op());
            }
        } catch (Throwable t) {
            for (Slot slot : created) {
                if (slot != null) {
                    slot.accel.destroy();
                    slot.buildScratch.destroy();
                    slot.updateScratch.destroy();
                    slot.vertices.destroy();
                    slot.radii.destroy();
                }
            }
            throw t;
        }
        slots = created;
    }

    /**
     * Write every primitive: live segments first (endpoints converted to terrain-rebase space, so the
     * TLAS instance stays an identity transform), then degenerate (both radii 0, finite coordinates)
     * filler for unused capacity — never NaN, so the active/inactive state of the fixed topology
     * never changes across an UPDATE.
     */
    private void writeSlot(Slot slot, List<float[]> segments, int rbx, int rby, int rbz) {
        float[] v = new float[CAPACITY * 6];
        float[] rr = new float[CAPACITY * 2];
        int vi = 0;
        int ri = 0;
        int count = Math.min(segments.size(), CAPACITY);
        for (int i = 0; i < count; i++) {
            float[] seg = segments.get(i);
            v[vi++] = seg[0] - rbx;
            v[vi++] = seg[1] - rby;
            v[vi++] = seg[2] - rbz;
            v[vi++] = seg[3] - rbx;
            v[vi++] = seg[4] - rby;
            v[vi++] = seg[5] - rbz;
            rr[ri++] = LINE_RADIUS;
            rr[ri++] = LINE_RADIUS;
        }
        for (int i = count; i < CAPACITY; i++) {
            v[vi++] = 0f;
            v[vi++] = 0f;
            v[vi++] = 0f;
            v[vi++] = 0f;
            v[vi++] = 0f;
            v[vi++] = 0f;
            rr[ri++] = 0f;
            rr[ri++] = 0f;
        }
        MemoryUtil.memFloatBuffer(slot.vertices.mapped, CAPACITY * 6).put(v, 0, CAPACITY * 6);
        MemoryUtil.memFloatBuffer(slot.radii.mapped, CAPACITY * 2).put(rr, 0, CAPACITY * 2);
        slot.vertices.flush(0L, (long) CAPACITY * 6 * Float.BYTES);
        slot.radii.flush(0L, (long) CAPACITY * 2 * Float.BYTES);
    }
}
