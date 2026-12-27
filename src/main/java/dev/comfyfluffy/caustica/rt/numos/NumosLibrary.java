package dev.comfyfluffy.caustica.rt.numos;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;

/**
 * FFM bindings for the NUMOS sky/cloud shim ({@code numosshim.dll}, see
 * {@code native/numos_shim/numos_shim.h}). Java passes raw Vulkan handles and pre-packed flat
 * structs; the shim owns the NUMOS Renderer and its Vulkan IGpu.
 */
public final class NumosLibrary {
    private static final Linker LINKER = Linker.nativeLinker();

    private final MethodHandle create;
    private final MethodHandle destroy;
    private final MethodHandle lastError;
    private final MethodHandle setSetting;
    private final MethodHandle resetSettings;
    private final MethodHandle loadNightsky;
    private final MethodHandle setLinearViewZ;
    private final MethodHandle beginFrame;
    private final MethodHandle dispatchPostDepth;
    private final MethodHandle endFrame;
    private final MethodHandle outputs;
    private final MethodHandle requestLightning;
    private final MethodHandle cameraSize;
    private final MethodHandle copyCamera;

    private NumosLibrary(SymbolLookup lookup) {
        // void* numosshim_create(u64 physicalDevice, u64 device, const char* spirvDir, u32 framesInFlight, int rayQuery)
        this.create = handle(lookup, "numosshim_create", FunctionDescriptor.of(
                ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
        this.destroy = handle(lookup, "numosshim_destroy", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        this.lastError = handle(lookup, "numosshim_last_error", FunctionDescriptor.of(ValueLayout.ADDRESS));
        // int numosshim_set_setting(shim, const char* key, const char* value)
        this.setSetting = handle(lookup, "numosshim_set_setting", FunctionDescriptor.of(
                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
        this.resetSettings = handle(lookup, "numosshim_reset_settings", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        this.loadNightsky = handle(lookup, "numosshim_load_nightsky", FunctionDescriptor.of(
                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
        this.setLinearViewZ = handle(lookup, "numosshim_set_linear_view_z", FunctionDescriptor.ofVoid(
                ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
        this.beginFrame = handle(lookup, "numosshim_begin_frame", FunctionDescriptor.of(
                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
        this.dispatchPostDepth = handle(lookup, "numosshim_dispatch_post_depth", FunctionDescriptor.of(
                ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
        this.endFrame = handle(lookup, "numosshim_end_frame", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        this.outputs = handle(lookup, "numosshim_outputs", FunctionDescriptor.of(
                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
        this.requestLightning = handle(lookup, "numosshim_request_lightning", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        this.cameraSize = handle(lookup, "numosshim_camera_size", FunctionDescriptor.of(ValueLayout.JAVA_INT));
        this.copyCamera = handle(lookup, "numosshim_copy_camera", FunctionDescriptor.ofVoid(
                ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
    }

    public static NumosLibrary load(Path dll) {
        return new NumosLibrary(SymbolLookup.libraryLookup(dll, Arena.global()));
    }

    private static MethodHandle handle(SymbolLookup lookup, String name, FunctionDescriptor desc) {
        return LINKER.downcallHandle(lookup.find(name)
                .orElseThrow(() -> new IllegalStateException("numosshim missing export " + name)), desc);
    }

    public MemorySegment create(long physicalDevice, long device, MemorySegment spirvDir, int framesInFlight,
                                boolean rayQuery) {
        try {
            return (MemorySegment) this.create.invokeExact(physicalDevice, device, spirvDir, framesInFlight,
                    rayQuery ? 1 : 0);
        } catch (Throwable t) {
            throw new RuntimeException("numosshim_create failed", t);
        }
    }

    public void destroy(MemorySegment shim) {
        try {
            this.destroy.invokeExact(shim);
        } catch (Throwable t) {
            throw new RuntimeException("numosshim_destroy failed", t);
        }
    }

    public String lastError() {
        try {
            MemorySegment p = (MemorySegment) this.lastError.invokeExact();
            if (p.address() == 0L) {
                return "";
            }
            return p.reinterpret(4096L).getString(0L);
        } catch (Throwable t) {
            return "numosshim_last_error failed: " + t;
        }
    }

    public boolean setSetting(MemorySegment shim, MemorySegment key, MemorySegment value) {
        try {
            return ((int) this.setSetting.invokeExact(shim, key, value)) != 0;
        } catch (Throwable t) {
            throw new RuntimeException("numosshim_set_setting failed", t);
        }
    }

    public void resetSettings(MemorySegment shim) {
        try {
            this.resetSettings.invokeExact(shim);
        } catch (Throwable t) {
            throw new RuntimeException("numosshim_reset_settings failed", t);
        }
    }

    public boolean loadNightsky(MemorySegment shim, MemorySegment dir) {
        try {
            return ((int) this.loadNightsky.invokeExact(shim, dir)) != 0;
        } catch (Throwable t) {
            throw new RuntimeException("numosshim_load_nightsky failed", t);
        }
    }

    public void setLinearViewZ(MemorySegment shim, long vkImage, int width, int height) {
        try {
            this.setLinearViewZ.invokeExact(shim, vkImage, width, height);
        } catch (Throwable t) {
            throw new RuntimeException("numosshim_set_linear_view_z failed", t);
        }
    }

    public boolean beginFrame(MemorySegment shim, MemorySegment frame) {
        try {
            return ((int) this.beginFrame.invokeExact(shim, frame)) != 0;
        } catch (Throwable t) {
            throw new RuntimeException("numosshim_begin_frame failed", t);
        }
    }

    public boolean dispatchPostDepth(MemorySegment shim) {
        try {
            return ((int) this.dispatchPostDepth.invokeExact(shim)) != 0;
        } catch (Throwable t) {
            throw new RuntimeException("numosshim_dispatch_post_depth failed", t);
        }
    }

    public void endFrame(MemorySegment shim) {
        try {
            this.endFrame.invokeExact(shim);
        } catch (Throwable t) {
            throw new RuntimeException("numosshim_end_frame failed", t);
        }
    }

    public boolean outputs(MemorySegment shim, MemorySegment out) {
        try {
            return ((int) this.outputs.invokeExact(shim, out)) != 0;
        } catch (Throwable t) {
            throw new RuntimeException("numosshim_outputs failed", t);
        }
    }

    public void requestLightning(MemorySegment shim) {
        try {
            this.requestLightning.invokeExact(shim);
        } catch (Throwable t) {
            throw new RuntimeException("numosshim_request_lightning failed", t);
        }
    }

    public int cameraSize() {
        try {
            return (int) this.cameraSize.invokeExact();
        } catch (Throwable t) {
            throw new RuntimeException("numosshim_camera_size failed", t);
        }
    }

    public void copyCamera(MemorySegment shim, MemorySegment dst, int bytes) {
        try {
            this.copyCamera.invokeExact(shim, dst, bytes);
        } catch (Throwable t) {
            throw new RuntimeException("numosshim_copy_camera failed", t);
        }
    }
}
