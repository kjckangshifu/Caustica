package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor.TrackedGraphicsUse;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.terrain.RtSectionBuilder.PreparedSection;
import dev.comfyfluffy.caustica.rt.terrain.RtSectionBuilder.PreparedWind;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Mutable GPU section-table state owned by the render thread. This class centralizes the table buffer, slot
 * registry, and published static-instance list here while {@link RtTerrain} retains publication order.
 *
 * <p>A section can own up to two table slots and two TLAS instances: its static main geometry (solid, static
 * cutout, translucent, water) and its wind-deformed cutout geometry, which lives in a separate updatable BLAS
 * ring slot. Both slots carry the same {@code Section} record layout; the wind entry's triangle base is zero
 * because its primitive/UV buffers start at the first wind triangle and the wind BLAS has only the cutout
 * bucket populated.
 */
final class RtSectionTable {
    private static final int SECTION_ENTRY_BYTES = 32;
    RtBuffer buffer;
    int capacity;
    int nextSlot;
    final LongArrayList freeSlots = new LongArrayList();
    final ArrayList<SectionGeom> slots = new ArrayList<>();
    final ArrayList<RtAccel.Instance> instanceList = new ArrayList<>();
    private final ConcurrentLinkedQueue<Generation> recycledGenerations = new ConcurrentLinkedQueue<>();
    List<RtAccel.Instance> instances;
    private long dirtyStart = Long.MAX_VALUE;
    private long dirtyEnd;

    long address() {
        return buffer.deviceAddress;
    }

    int liveSlotCapacity(List<PreparedSection> prepared,
                         Long2ObjectOpenHashMap<SectionGeom> resident) {
        int needed = nextSlot;
        int free = freeSlots.size();
        for (PreparedSection ps : prepared) {
            SectionGeom prev = resident.get(ps.key());
            if (ps.blas() != null) {
                if (prev != null && prev.slot >= 0) {
                    needed = Math.max(needed, prev.slot + 1);
                } else if (free > 0) {
                    free--;
                } else {
                    needed++;
                }
            }
            if (ps.wind() != null) {
                if (prev != null && prev.windSlot >= 0) {
                    needed = Math.max(needed, prev.windSlot + 1);
                } else if (free > 0) {
                    free--;
                } else {
                    needed++;
                }
            }
        }
        return needed;
    }

    /** Acquire a writable copy-on-write generation and return the previous graphics-owned generation. */
    Generation beginWriteGeneration(RtContext ctx, int minCapacity) {
        int newCapacity = CausticaConfig.Rt.Terrain.SECTION_TABLE_INITIAL_CAPACITY.value();
        newCapacity = Math.max(newCapacity, capacity);
        while (newCapacity < minCapacity) {
            newCapacity <<= 1;
        }
        Generation writable = acquireGeneration(ctx, newCapacity);
        RtBuffer newTable = writable.buffer;
        newCapacity = writable.capacity;
        Generation oldGeneration = buffer == null ? null : new Generation(buffer, capacity);
        int oldCapacity = capacity;
        buffer = newTable;
        capacity = newCapacity;
        if (oldGeneration != null && oldCapacity > 0) {
            MemoryUtil.memCopy(oldGeneration.buffer.mapped, newTable.mapped,
                    (long) oldCapacity * SECTION_ENTRY_BYTES);
            markDirty(0L, (long) oldCapacity * SECTION_ENTRY_BYTES);
        }
        return oldGeneration;
    }

    void ensureEmpty(RtContext ctx) {
        if (buffer == null) {
            int initialCapacity = CausticaConfig.Rt.Terrain.SECTION_TABLE_INITIAL_CAPACITY.value();
            Generation generation = acquireGeneration(ctx, initialCapacity);
            buffer = generation.buffer;
            capacity = generation.capacity;
        }
        if (instances == null) {
            instances = instanceList;
        }
    }

    Generation detachGeneration() {
        if (buffer == null) {
            return null;
        }
        Generation generation = new Generation(buffer, capacity);
        buffer = null;
        capacity = 0;
        return generation;
    }

    /** Called after this generation's graphics timeline value completes. */
    void recycleGeneration(Generation generation) {
        recycledGenerations.add(generation);
    }

    void destroyRecycledGenerations() {
        Generation generation;
        while ((generation = recycledGenerations.poll()) != null) {
            generation.buffer.destroy();
        }
    }

    private Generation acquireGeneration(RtContext ctx, int minCapacity) {
        Generation generation;
        while ((generation = recycledGenerations.poll()) != null) {
            if (generation.capacity >= minCapacity) {
                return generation;
            }
            ctx.gpuExecutor().retireUnpublished(generation.buffer::destroy);
        }
        int storage = org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        RtBuffer buffer = ctx.createBuffer((long) minCapacity * SECTION_ENTRY_BYTES, storage, true,
                "terrain section table " + minCapacity + " slots");
        return new Generation(buffer, minCapacity);
    }

    record Generation(RtBuffer buffer, int capacity) {
    }

    int allocateSlot() {
        int slot = !freeSlots.isEmpty()
                ? (int) freeSlots.removeLong(freeSlots.size() - 1)
                : nextSlot++;
        while (slots.size() <= slot) {
            slots.add(null);
        }
        return slot;
    }

    void releaseSlot(SectionGeom geom, boolean wind) {
        int slot = wind ? geom.windSlot : geom.slot;
        if (slot < 0) {
            return;
        }
        slots.set(slot, null);
        freeSlots.add(slot);
        if (wind) {
            geom.windSlot = -1;
        } else {
            geom.slot = -1;
        }
    }

    void removeInstanceEntry(SectionGeom geom, int index, boolean wind) {
        if (index < 0) {
            return;
        }
        int lastIndex = instanceList.size() - 1;
        if (index != lastIndex) {
            RtAccel.Instance moved = instanceList.get(lastIndex);
            instanceList.set(index, moved);
            SectionGeom owner = slots.get(moved.customIndex());
            if (owner != null) {
                if (owner.slot == moved.customIndex()) {
                    owner.instanceIndex = index;
                } else {
                    owner.windInstanceIndex = index;
                }
            }
        }
        instanceList.remove(lastIndex);
        if (wind) {
            geom.windInstanceIndex = -1;
        } else {
            geom.instanceIndex = -1;
        }
    }

    void removePublished(Long2ObjectOpenHashMap<SectionGeom> resident,
                         LongOpenHashSet published, SectionGeom geom) {
        SectionGeom current = resident.get(geom.key);
        if (current == geom) {
            resident.remove(geom.key);
        }
        published.remove(geom.key);
        removeInstanceEntry(geom, geom.windInstanceIndex, true);
        removeInstanceEntry(geom, geom.instanceIndex, false);
        releaseSlot(geom, true);
        releaseSlot(geom, false);
    }

    void write(SectionGeom geom) {
        long offset = (long) geom.slot * SECTION_ENTRY_BYTES;
        long base = buffer.mapped + offset;
        MemoryUtil.memPutLong(base, geom.material.deviceAddress);
        MemoryUtil.memPutLong(base + 8, geom.uvs.deviceAddress);
        MemoryUtil.memPutInt(base + 16, geom.triBase[0]);
        MemoryUtil.memPutInt(base + 20, geom.triBase[1]);
        MemoryUtil.memPutInt(base + 24, geom.triBase[2]);
        MemoryUtil.memPutInt(base + 28, geom.triBase[3]);
        markDirty(offset, SECTION_ENTRY_BYTES);
    }

    /** Wind primitive/UV buffers start at the first wind triangle, so every bucket base is zero. */
    void writeWind(SectionGeom geom) {
        PreparedWind wind = geom.wind;
        long offset = (long) geom.windSlot * SECTION_ENTRY_BYTES;
        long base = buffer.mapped + offset;
        MemoryUtil.memPutLong(base, wind.material.deviceAddress);
        MemoryUtil.memPutLong(base + 8, wind.uvs.deviceAddress);
        MemoryUtil.memPutInt(base + 16, 0);
        MemoryUtil.memPutInt(base + 20, 0);
        MemoryUtil.memPutInt(base + 24, 0);
        MemoryUtil.memPutInt(base + 28, 0);
        markDirty(offset, SECTION_ENTRY_BYTES);
    }

    /** Publish every copy/patch made to the writable generation with one VMA flush. */
    void flushWrites() {
        if (dirtyStart == Long.MAX_VALUE) {
            return;
        }
        buffer.flush(dirtyStart, dirtyEnd - dirtyStart);
        dirtyStart = Long.MAX_VALUE;
        dirtyEnd = 0L;
    }

    private void markDirty(long offset, long length) {
        dirtyStart = Math.min(dirtyStart, offset);
        dirtyEnd = Math.max(dirtyEnd, offset + length);
    }

    RtAccel.Instance instanceFor(SectionGeom geom, int rbx, int rby, int rbz) {
        return new RtAccel.Instance(transform(geom, rbx, rby, rbz), geom.blas.deviceAddress, geom.slot);
    }

    RtAccel.Instance windInstanceFor(SectionGeom geom, int rbx, int rby, int rbz) {
        return new RtAccel.Instance(transform(geom, rbx, rby, rbz),
                geom.windState.currentBlasAddress, geom.windSlot);
    }

    /** Rebuild an existing instance for a new rebase origin, keeping wind instances on their current ring BLAS. */
    RtAccel.Instance rebaseInstance(RtAccel.Instance old, SectionGeom geom, int rbx, int rby, int rbz) {
        if (geom.slot == old.customIndex()) {
            return instanceFor(geom, rbx, rby, rbz);
        }
        return windInstanceFor(geom, rbx, rby, rbz);
    }

    private static float[] transform(SectionGeom geom, int rbx, int rby, int rbz) {
        return new float[]{1, 0, 0, geom.sx - rbx, 0, 1, 0, geom.sy - rby,
                0, 0, 1, geom.sz - rbz};
    }

    /** Per-section wind ring runtime state: rotating BLAS/vertex slots and the last displaced pose flag. */
    static final class WindState {
        final TrackedGraphicsUse[] slotUse;
        final float[] scratch;
        int ringSlot;
        long currentBlasAddress;
        boolean displaced;

        WindState(PreparedWind wind) {
            slotUse = new TrackedGraphicsUse[wind.accels.length];
            for (int i = 0; i < slotUse.length; i++) {
                slotUse[i] = new TrackedGraphicsUse();
            }
            scratch = new float[wind.vertCount * 3];
            currentBlasAddress = wind.accels[0].deviceAddress;
        }
    }

    /** GPU residency for one section: shader attributes + compacted BLAS + world section origin. */
    static final class SectionGeom {
        final long key;
        final RtBuffer uvs;
        final RtBuffer material;
        /** Null for a wind-only section. */
        final RtAccel blas;
        final int[] triBase;
        final int sx;
        final int sy;
        final int sz;
        /** Packed section-local RIS light records (possibly empty); flattened at publish. */
        final float[] lights;
        /** Wind-deformed cutout geometry; null when the section has none. */
        final PreparedWind wind;
        final WindState windState;
        int slot = -1;
        int instanceIndex = -1;
        int windSlot = -1;
        int windInstanceIndex = -1;

        SectionGeom(long key, RtBuffer uvs, RtBuffer material,
                    RtAccel blas, int[] triBase, int sx, int sy, int sz, float[] lights, PreparedWind wind) {
            this.key = key;
            this.uvs = uvs;
            this.material = material;
            this.blas = blas;
            this.triBase = triBase;
            this.sx = sx;
            this.sy = sy;
            this.sz = sz;
            this.lights = lights;
            this.wind = wind;
            this.windState = wind != null ? new WindState(wind) : null;
        }

        void destroy() {
            if (blas != null) {
                blas.destroy();
            }
            if (material != null) {
                material.destroy();
            }
            if (uvs != null) {
                uvs.destroy();
            }
            if (wind != null) {
                wind.destroy();
            }
        }
    }
}
