package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.entity.RtEntities;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor.TrackedGraphicsUse;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Ray-traced precipitation: the first consumer of
 * {@code VK_NV_ray_tracing_linear_swept_spheres} (LSS) in the ray-traced world. When the device
 * enables the extension and the {@code lss} settings are on, falling rain is
 * drawn as thin capsule LSS primitives and snow as zero-length spheres (both endpoints equal) that
 * the hardware intersects directly, replacing the vanilla rain/snow billboard particles (which the
 * entity capture then skips; every other particle keeps the billboard path).
 *
 * <p>One LSS BLAS rotates through {@value #RING} slots like the wind-section rings: each slot owns
 * host-visible vertex ({@code float3} endpoint pairs) and radius buffers plus a persistent
 * ALLOW_UPDATE acceleration structure and update scratch. Per frame the current slot is rewritten on
 * the CPU (guarded by its graphics-use token), flushed, and refit in place; the TLAS gets a single
 * identity-transform instance whose mask restricts visibility to the primary camera ray, mirroring
 * the billboard particle instance. The pool simulates its own drops (positions, fall speed, storm
 * drift) in world space in a camera-centred volume; particles leaving the volume or falling below
 * the camera respawn inside it.
 *
 * <p>Unused capacity is written as degenerate primitives (both radii 0 at finite coordinates), never
 * NaN: an LSS primitive with any NaN position/radius component is <em>inactive</em> and the
 * active/inactive state must not change across an UPDATE, while degenerate↔non-degenerate
 * transitions are explicitly allowed. Slots are allocated lazily on the first raining frame and kept
 * until {@link #destroy()} (teardown runs with the device idle, so no completion wait is needed).
 */
public final class RtPrecipitation {
    /** Ring depth: enough slots that a slot is never rewritten while its previous use is in flight. */
    private static final int RING = 3;
    /** Fixed LSS primitive capacity. The amount setting scales what fraction is live per frame. */
    private static final int CAPACITY = 4096;
    private static final int AS_INPUT = org.lwjgl.vulkan.KHRAccelerationStructure
            .VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
    /** Particles are primary-ray-only, matching the billboard particle instance mask. */
    private static final int PRIMARY_MASK = 0x02;
    private static final float[] IDENTITY = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0};
    /** Rain streak length in blocks; also clamps the capsule drawn along the drop's velocity. */
    private static final float STREAK_LENGTH = 0.55f;

    /**
     * Whether the LSS precipitation path is active on this device/config, in which case the vanilla
     * rain/snow drop billboards are replaced instead of captured.
     */
    public static boolean active() {
        return CausticaConfig.Rt.Lss.ENABLED.value() && CausticaConfig.Rt.Lss.PRECIPITATION.value()
                && RtDeviceBringup.lssEnabled();
    }

    /** BLAS ops to record and TLAS instances to merge for one frame; {@code EMPTY} when idle. */
    public record Frame(List<RtAccel.PreparedBlas> blasOps, List<RtAccel.Instance> instances) {
        public static final Frame EMPTY = new Frame(List.of(), List.of());
    }

    private static final class Slot {
        final RtBuffer vertices;      // host-visible float3[2N]: capsule endpoints / sphere centers
        final RtBuffer radii;         // host-visible float[2N]
        final RtAccel accel;
        final RtBuffer buildScratch;  // retained with the pool (see UpdatableLssBuild)
        final RtBuffer updateScratch;
        final RtAccel.PreparedBlas buildOp;
        final TrackedGraphicsUse graphicsUse = new TrackedGraphicsUse();
        boolean built;                // the initial BUILD op has been recorded for this slot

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

    // CPU particle pool (render-thread only). World-space positions; converted to terrain-rebase
    // space when written into the slot buffers, so the TLAS instance stays an identity transform.
    private final double[] posX = new double[CAPACITY];
    private final double[] posY = new double[CAPACITY];
    private final double[] posZ = new double[CAPACITY];
    private final float[] fallSpeed = new float[CAPACITY];
    private final float[] radius = new float[CAPACITY];
    private final float[] phase = new float[CAPACITY];
    private final boolean[] snow = new boolean[CAPACITY];
    private final float[] vertexScratch = new float[CAPACITY * 6];
    private final float[] radiusScratch = new float[CAPACITY * 2];
    private int liveCount;
    private final Random random = new Random(0x636175737469L);

    /**
     * Simulate one frame, rewrite the next ring slot's vertex/radius buffers, and return its refit
     * (or, on the first raining frames, the initial BUILD) op plus the TLAS instance referencing it.
     * Returns {@link Frame#EMPTY} while the weather intensity (times the amount setting) leaves
     * nothing to draw; no slot is touched and the previous frame's instance simply drops out of the
     * per-frame TLAS.
     */
    public Frame update(RtContext ctx, RtGpuExecutor.GraphicsUse graphicsUse,
                        RtGpuExecutor.GraphicsUseWaiter waiter, RtWeather weather, float storm,
                        double camX, double camY, double camZ, int rbx, int rby, int rbz,
                        float time, float dt) {
        float intensity = Math.clamp(weather.precipitation * (1.0f / 1.25f), 0f, 1f);
        float density = CausticaConfig.Rt.Lss.PRECIPITATION_AMOUNT.value() * 0.5f;
        int want = (int) (CAPACITY * intensity * density);
        if (want == 0) {
            return Frame.EMPTY;
        }
        if (slots == null) {
            ensureSlots(ctx);
        }
        if (want > liveCount) {
            float range = CausticaConfig.Rt.Lss.PRECIPITATION_RANGE.value();
            for (int i = liveCount; i < want; i++) {
                spawn(i, camX, camY, camZ, weather.snowing, range);
            }
        }
        liveCount = want;
        RtFrameStats.FRAME.count("lssPrecipitation", want);

        simulate(weather.snowing, storm, camX, camY, camZ, time, dt);

        cursor = (cursor + 1) % RING;
        Slot slot = slots[cursor];
        // Complete the slot's prior graphics use before rewriting its buffers or refitting its AS:
        // the previous frame's trace may still be reading both.
        waiter.await(slot.graphicsUse);
        writeSlot(slot, rbx, rby, rbz, time);

        List<RtAccel.PreparedBlas> ops = new ArrayList<>(RING);
        pendingUse.clear();
        for (Slot s : slots) {
            if (!s.built) {
                // First use: record every slot's initial BUILD (slot i's op reads its own buffers;
                // the cursor slot's was just rewritten, the others still hold their degenerate
                // initial contents and are only referenced once their turn comes around).
                ops.add(s.buildOp);
                s.built = true;
                pendingUse.add(s);
            }
        }
        if (ops.isEmpty()) {
            ops.add(RtAccel.refitLssUpdate(slot.accel, slot.updateScratch, slot.vertices.deviceAddress,
                    slot.radii.deviceAddress, CAPACITY, "precipitation BLAS refit"));
            pendingUse.add(slot);
        }
        RtAccel.Instance instance = new RtAccel.Instance(IDENTITY, slot.accel.deviceAddress,
                RtEntities.PARTICLE_BIT, PRIMARY_MASK,
                RtAccel.SBT_ENTITY_OFFSET + RtAccel.ENTITY_BUCKET_ANY_HIT);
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
        liveCount = 0;
    }

    private void ensureSlots(RtContext ctx) {
        Slot[] created = new Slot[RING];
        try {
            for (int i = 0; i < RING; i++) {
                RtBuffer vertices = ctx.createBuffer((long) CAPACITY * 6 * Float.BYTES, AS_INPUT, true,
                        "precipitation vertices " + i);
                RtBuffer radii = ctx.createBuffer((long) CAPACITY * 2 * Float.BYTES, AS_INPUT, true,
                        "precipitation radii " + i);
                // Zero every slot's buffers up front: the first raining frame records BUILD ops for
                // ALL slots, and only the cursor slot has been rewritten by then. VMA may recycle a
                // previously freed allocation containing stale garbage, and a negative radius
                // violates VUID-radiusData-10426 (undefined behavior — device fault). All-zero
                // radii are valid degenerate primitives.
                MemoryUtil.memSet(vertices.mapped, 0, vertices.size);
                MemoryUtil.memSet(radii.mapped, 0, radii.size);
                vertices.flush();
                radii.flush();
                RtAccel.UpdatableLssBuild build = RtAccel.prepareUpdatableLssBlas(ctx,
                        vertices.deviceAddress, radii.deviceAddress, CAPACITY, "precipitation BLAS " + i);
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

    /** (Re)seed one drop inside the camera-centred spawn cylinder, above the camera. */
    private void spawn(int i, double camX, double camY, double camZ, boolean snowKind, float range) {
        double angle = random.nextDouble() * Math.PI * 2.0;
        double r = Math.sqrt(random.nextDouble()) * range;
        posX[i] = camX + Math.cos(angle) * r;
        posZ[i] = camZ + Math.sin(angle) * r;
        posY[i] = camY + 6.0 + random.nextDouble() * 12.0;
        snow[i] = snowKind;
        phase[i] = random.nextFloat() * (float) (Math.PI * 2.0);
        if (snowKind) {
            fallSpeed[i] = 1.6f + random.nextFloat() * 1.6f;
            radius[i] = 0.028f + random.nextFloat() * 0.022f;
        } else {
            fallSpeed[i] = 20.0f + random.nextFloat() * 8.0f;
            radius[i] = 0.014f + random.nextFloat() * 0.008f;
        }
    }

    private void simulate(boolean snowing, float storm, double camX, double camY, double camZ,
                          float time, float dt) {
        // Storm drift wanders slowly instead of blowing one fixed way; per-flake sway is applied at
        // write time so the integration stays a simple fall + shared drift.
        float windX = storm * 0.5f * (float) Math.sin(time * 0.07f + 1.3f);
        float windZ = storm * 0.5f * (float) Math.cos(time * 0.059f);
        double killY = camY - 12.0;
        float range = CausticaConfig.Rt.Lss.PRECIPITATION_RANGE.value();
        double respawnR2 = (range * 1.4) * (range * 1.4);
        for (int i = 0; i < liveCount; i++) {
            posY[i] -= fallSpeed[i] * dt;
            posX[i] += windX * dt;
            posZ[i] += windZ * dt;
            double dx = posX[i] - camX;
            double dz = posZ[i] - camZ;
            if (posY[i] < killY || dx * dx + dz * dz > respawnR2) {
                spawn(i, camX, camY, camZ, snowing, range);
            }
        }
    }

    /**
     * Write every primitive: live drops/flakes first, then degenerate (both radii 0, finite
     * coordinates) filler for unused capacity — never NaN, so the active/inactive state of the fixed
     * topology never changes across an UPDATE.
     */
    private void writeSlot(Slot slot, int rbx, int rby, int rbz, float time) {
        float[] v = vertexScratch;
        float[] rr = radiusScratch;
        int vi = 0;
        int ri = 0;
        float stormX = stormDriftX(time);
        for (int i = 0; i < liveCount; i++) {
            float x = (float) (posX[i] - rbx);
            float y = (float) (posY[i] - rby);
            float z = (float) (posZ[i] - rbz);
            float r = radius[i];
            if (snow[i]) {
                float sway = (float) Math.sin(time * 1.3f + phase[i]) * 0.35f;
                // Zero-length LSS (p0 == p1) renders as a sphere with the CHAINED endcaps.
                v[vi++] = x + sway;
                v[vi++] = y;
                v[vi++] = z;
                v[vi++] = x + sway;
                v[vi++] = y;
                v[vi++] = z;
            } else {
                // Capsule along the drop's velocity (fall + storm drift), trailing above the position.
                float vx = stormX;
                float vy = -fallSpeed[i];
                float vz = stormDriftZ(time);
                float len = Math.clamp(fallSpeed[i] * 0.025f, 0.35f, STREAK_LENGTH);
                float scale = len / (float) Math.sqrt(vx * vx + vy * vy + vz * vz);
                v[vi++] = x;
                v[vi++] = y;
                v[vi++] = z;
                v[vi++] = x + vx * scale;
                v[vi++] = y + vy * scale;
                v[vi++] = z + vz * scale;
            }
            rr[ri++] = r;
            rr[ri++] = r;
        }
        // Unused-capacity filler: any finite position works (rebase origin); zero radii make the
        // primitive degenerate and invisible while keeping it active.
        for (int i = liveCount; i < CAPACITY; i++) {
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

    private float stormDriftX(float time) {
        return (float) Math.sin(time * 0.07f + 1.3f);
    }

    private float stormDriftZ(float time) {
        return (float) Math.cos(time * 0.059f);
    }
}
