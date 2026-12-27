package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor.TrackedGraphicsUse;
import dev.comfyfluffy.caustica.rt.entity.RtEntities;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Ray-traced lightning bolts: emissive chains of capsule LSS primitives. Vanilla draws bolts as
 * camera-facing quads that the taken-over world renderer drops entirely, so a strike was previously
 * invisible in the ray-traced world; here each bolt becomes a jagged main column (segmented every two
 * blocks with random horizontal wander, tapering radius) plus a few shorter thinner side branches,
 * regenerated every frame so the bolt flickers like vanilla's. The hit shaders mark the chain
 * strongly emissive, and because the instance is visible to secondary rays the GI/specular bounces
 * that strike it gather that emission — the bolt lights the surrounding scene for free through the
 * ordinary path-tracing loop (it is not in the RIS emitter list, so no NEE wiring is needed).
 *
 * <p>Same ring-slot pattern as {@link RtLssLines}: {@value #RING} slots of host-visible vertex/radius
 * buffers plus a persistent ALLOW_UPDATE BLAS and update scratch; per frame the current slot is
 * rewritten (guarded by its graphics-use token), flushed, and refit in place, and the TLAS gets one
 * identity-transform instance. Unused capacity is degenerate primitives (both radii 0, finite
 * coordinates) — never NaN, so the active/inactive state never changes across an UPDATE.
 */
public final class RtLssLightning {
    private static final int RING = 3;
    private static final int CAPACITY = 96;
    private static final int AS_INPUT = org.lwjgl.vulkan.KHRAccelerationStructure
            .VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
    /** Primary + secondary rays: the bolt is seen directly, lights bounces, and shows in reflections. */
    private static final int BOLT_MASK = 0x03;
    private static final float[] IDENTITY = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0};
    /** Main column: segments stepping up this many blocks, ~16 blocks total. */
    private static final float STEP = 2.0f;
    private static final int STEPS = 8;
    private static final float MAIN_RADIUS_BASE = 0.06f;
    private static final float MAIN_RADIUS_TIP = 0.02f;
    private static final float BRANCH_RADIUS = 0.02f;
    /** Max bolts per frame (each costs ~24 primitives of the {@value #CAPACITY} budget). */
    private static final int MAX_BOLTS = 4;

    /** Whether the LSS lightning path is active on this device/config (entity capture then collects bolts). */
    public static boolean active() {
        return CausticaConfig.Rt.Lss.ENABLED.value() && CausticaConfig.Rt.Lss.LIGHTNING.value()
                && RtDeviceBringup.lssEnabled();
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
    /** Re-seeded every update so the jagged shape flickers frame to frame, like vanilla's bolt. */
    private int frameSeq;

    /**
     * Generate this frame's bolt chains from the captured anchors (world x/y/z + entity id per bolt)
     * and write them into the next ring slot, returning its refit (or first-frame BUILD) op plus the
     * TLAS instance. Returns {@link Frame#EMPTY} when there is no active bolt.
     */
    public Frame update(RtContext ctx, RtGpuExecutor.GraphicsUse graphicsUse,
                        RtGpuExecutor.GraphicsUseWaiter waiter, List<float[]> bolts,
                        int rbx, int rby, int rbz) {
        if (bolts == null || bolts.isEmpty()) {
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
        int primCount = writeSlot(slot, bolts, rbx, rby, rbz);
        if (primCount == 0) {
            return Frame.EMPTY;
        }

        List<RtAccel.PreparedBlas> ops = new ArrayList<>(RING);
        pendingUse.clear();
        for (Slot s : slots) {
            if (!s.built) {
                // First use: record every slot's initial BUILD (the cursor slot reads the chains just
                // written; the others still hold their degenerate initial contents and are only
                // referenced once their turn comes around).
                ops.add(s.buildOp);
                s.built = true;
                pendingUse.add(s);
            }
        }
        if (ops.isEmpty()) {
            ops.add(RtAccel.refitLssUpdate(slot.accel, slot.updateScratch, slot.vertices.deviceAddress,
                    slot.radii.deviceAddress, CAPACITY, "lss lightning BLAS refit"));
            pendingUse.add(slot);
        }
        RtAccel.Instance instance = new RtAccel.Instance(IDENTITY, slot.accel.deviceAddress,
                RtEntities.PARTICLE_BIT | RtEntities.LSS_LIGHTNING_BIT, BOLT_MASK,
                RtAccel.SBT_ENTITY_OFFSET + RtAccel.ENTITY_BUCKET_ANY_HIT);
        RtFrameStats.FRAME.count("lssLightningPrims", primCount);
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
                        "lss lightning vertices " + i);
                RtBuffer radii = ctx.createBuffer((long) CAPACITY * 2 * Float.BYTES, AS_INPUT, true,
                        "lss lightning radii " + i);
                // Zero every slot's buffers up front: the first bolt frame records BUILD ops for ALL
                // slots, and only the cursor slot has been rewritten by then. VMA may recycle a
                // previously freed allocation containing stale garbage, and a negative radius
                // violates VUID-radiusData-10426 (undefined behavior — device fault). All-zero
                // radii are valid degenerate primitives.
                MemoryUtil.memSet(vertices.mapped, 0, vertices.size);
                MemoryUtil.memSet(radii.mapped, 0, radii.size);
                vertices.flush();
                radii.flush();
                RtAccel.UpdatableLssBuild build = RtAccel.prepareUpdatableLssBlas(ctx,
                        vertices.deviceAddress, radii.deviceAddress, CAPACITY, "lss lightning BLAS " + i);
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
     * Generate the jagged chains into the slot buffers (endpoints converted to terrain-rebase space,
     * so the TLAS instance stays an identity transform) and return the live primitive count; unused
     * capacity is degenerate (both radii 0, finite coordinates) filler — never NaN, so the
     * active/inactive state of the fixed topology never changes across an UPDATE.
     */
    private int writeSlot(Slot slot, List<float[]> bolts, int rbx, int rby, int rbz) {
        float[] v = new float[CAPACITY * 6];
        float[] rr = new float[CAPACITY * 2];
        int count = 0;
        int boltCount = Math.min(bolts.size(), MAX_BOLTS);
        for (int b = 0; b < boltCount && count < CAPACITY; b++) {
            float[] bolt = bolts.get(b);
            float ax = bolt[0];
            float ay = bolt[1];
            float az = bolt[2];
            Random rng = new Random((int) bolt[3] * 92821L ^ (long) frameSeq);
            float x = 0f;
            float z = 0f;
            for (int s = 0; s < STEPS && count < CAPACITY; s++) {
                // Strong per-segment wander (up to 1.5 blocks sideways) so the chain reads as a
                // jagged bolt, not a straight cylinder.
                float nx = x + (rng.nextFloat() - 0.5f) * 3.0f;
                float nz = z + (rng.nextFloat() - 0.5f) * 3.0f;
                float r0 = MAIN_RADIUS_BASE + (MAIN_RADIUS_TIP - MAIN_RADIUS_BASE) * (s / (float) STEPS);
                float r1 = MAIN_RADIUS_BASE + (MAIN_RADIUS_TIP - MAIN_RADIUS_BASE) * ((s + 1) / (float) STEPS);
                count = addSegment(v, rr, count, ax + x, ay + s * STEP, az + z,
                        ax + nx, ay + (s + 1) * STEP, az + nz, r0, r1, rbx, rby, rbz);
                x = nx;
                z = nz;
            }
            // A few thin side branches springing off mid-column, angled down and outward.
            int branches = 3 + rng.nextInt(2);
            for (int br = 0; br < branches && count < CAPACITY; br++) {
                float bx = x;
                float bz = z;
                float by = (2 + rng.nextInt(5)) * STEP;
                float dirX = (rng.nextFloat() - 0.5f) * 2f;
                float dirZ = (rng.nextFloat() - 0.5f) * 2f;
                int segs = 3 + rng.nextInt(2);
                for (int k = 0; k < segs && count < CAPACITY; k++) {
                    float nbx = bx + dirX * (0.9f + rng.nextFloat() * 0.9f);
                    float nbz = bz + dirZ * (0.9f + rng.nextFloat() * 0.9f);
                    float nby = by - (1.0f + rng.nextFloat() * 0.8f);
                    count = addSegment(v, rr, count, ax + bx, ay + by, az + bz,
                            ax + nbx, ay + nby, az + nbz, BRANCH_RADIUS, BRANCH_RADIUS, rbx, rby, rbz);
                    bx = nbx;
                    bz = nbz;
                    by = nby;
                }
            }
        }
        int live = count;
        frameSeq++;
        for (int i = count; i < CAPACITY; i++) {
            v[count * 6] = 0f;
            v[count * 6 + 1] = 0f;
            v[count * 6 + 2] = 0f;
            v[count * 6 + 3] = 0f;
            v[count * 6 + 4] = 0f;
            v[count * 6 + 5] = 0f;
            rr[count * 2] = 0f;
            rr[count * 2 + 1] = 0f;
            count++;
        }
        MemoryUtil.memFloatBuffer(slot.vertices.mapped, CAPACITY * 6).put(v, 0, CAPACITY * 6);
        MemoryUtil.memFloatBuffer(slot.radii.mapped, CAPACITY * 2).put(rr, 0, CAPACITY * 2);
        slot.vertices.flush(0L, (long) CAPACITY * 6 * Float.BYTES);
        slot.radii.flush(0L, (long) CAPACITY * 2 * Float.BYTES);
        return live;
    }

    private static int addSegment(float[] v, float[] rr, int count,
                                  float sx, float sy, float sz, float ex, float ey, float ez,
                                  float r0, float r1, int rbx, int rby, int rbz) {
        if (count >= CAPACITY) {
            return count;
        }
        int vi = count * 6;
        v[vi] = sx - rbx;
        v[vi + 1] = sy - rby;
        v[vi + 2] = sz - rbz;
        v[vi + 3] = ex - rbx;
        v[vi + 4] = ey - rby;
        v[vi + 5] = ez - rbz;
        rr[count * 2] = Math.max(r0, 0.001f);
        rr[count * 2 + 1] = Math.max(r1, 0.001f);
        return count + 1;
    }
}
