package dev.comfyfluffy.caustica.rt.numos;

import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.RtContext;
import net.fabricmc.loader.api.FabricLoader;
import org.joml.Matrix4fc;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Lifetime and per-frame glue for the NUMOS sky/cloud renderer: extracts the bundled SPIR-V passes,
 * night-sky catalogues and the numosshim native library, creates the shim on the game's VkDevice,
 * fills the flat frame struct from the camera matrices, and reads back the output handles.
 */
public final class NumosRuntime {
    public static final NumosRuntime INSTANCE = new NumosRuntime();
    private static final int[] EMPTY = new int[0];

    // NumosShimFrame offsets (native/numos_shim/numos_shim.h, 64-bit default alignment).
    private static final int F_CMD = 0;
    private static final int F_FRAME_INDEX = 8;
    private static final int F_DELTA = 16;
    private static final int F_CAMERA_CUT = 20;
    private static final int F_WORLD_CHANGED = 24;
    private static final int F_INTERIOR = 28;
    private static final int F_RENDER_W = 32;
    private static final int F_RENDER_H = 36;
    private static final int F_OUTPUT_W = 40;
    private static final int F_OUTPUT_H = 44;
    private static final int F_CAMERA_POS = 48;
    private static final int F_CAMERA_FWD = 60;
    private static final int F_WORLD_TO_VIEW = 72;
    private static final int F_VIEW_TO_PROJ = 136;
    private static final int F_PREV_WORLD_TO_VIEW = 200;
    private static final int F_PREV_VIEW_TO_PROJ = 264;
    private static final int F_VIEW_TO_WORLD = 328;
    private static final int F_PROJ_TO_VIEW = 392;
    private static final int F_NEAR = 456;
    private static final int F_JITTER_X = 460;
    private static final int F_JITTER_Y = 464;
    private static final int F_RIGHT_HANDED = 468;
    private static final int F_UNITS_PER_METER = 472;
    private static final int F_OPAQUE_TLAS = 480;
    public static final int FRAME_SIZE = 488;

    // NumosShimOutputs offsets.
    public static final int OUT_SIZE = 712;
    private static final int O_RADIANCE_SCALE = 0;
    private static final int O_LUX_PER_UNIT = 4;
    private static final int O_GROUND_LEVEL = 8;
    private static final int O_CLOUD_STRIDE = 12;
    private static final int O_CLOUD_ACTIVE = 16;
    private static final int O_ARGS_SIZE = 24;
    private static final int O_ARGS = 32;
    private static final int O_TRANSMITTANCE = 40;
    private static final int O_MULTISCATTERING = 56;
    private static final int O_SKY_VIEW = 72;
    private static final int O_CLOUD_SKY_TRANS = 88;
    private static final int O_CLOUD_SHADOW_MAP = 104;
    private static final int O_CLOUD_SECONDARY = 120;
    private static final int O_CLOUD_RENDER = 136;
    private static final int O_CLOUD_DEPTH = 152;
    private static final int O_AP_NEAR_SCATTER = 168;
    private static final int O_AP_FAR_SCATTER = 184;
    private static final int O_AP_FAR_TRANS = 200;
    private static final int O_AP_FROXEL_LIGHTING = 216;
    private static final int O_AP_FROXEL_AUX = 232;
    private static final int O_AP_TILE_DEPTH = 248;
    private static final int O_AP_LIGHTS = 264;
    private static final int O_AP_LIGHTS_SIZE = 272;
    private static final int O_AP_CLUSTERS = 280;
    private static final int O_AP_CLUSTERS_SIZE = 288;
    private static final int O_NIGHT_STAR_CELLS = 296;
    private static final int O_NIGHT_STARS = 304;
    private static final int O_NIGHT_MILKY_WAY = 312;
    private static final int O_NIGHT_STARLIGHT_LOW = 320;
    private static final int O_NIGHT_MOON = 336;

    private NumosLibrary lib;
    private MemorySegment shim;
    private Arena arena;
    private MemorySegment frameSegment;
    private MemorySegment outputsSegment;
    private boolean failed;
    private boolean initialized;
    private String lastLoggedSettingError = "";
    private int cameraBytes = 1424;
    private final float[] matrixScratch = new float[16];

    // Cached copy of the last outputs() read.
    public float radianceScale = 1f;
    public int argsSize;
    public long argsAddress;
    public boolean cloudCompositeActive;
    public long transmittanceLut, transmittanceLutView;
    public long multiscatteringLut, multiscatteringLutView;
    public long skyViewLut, skyViewLutView;
    public long cloudSkyTransmittanceLut, cloudSkyTransmittanceLutView;
    public long cloudShadowMap, cloudShadowMapView;
    public long cloudSecondaryLut, cloudSecondaryLutView;
    public long cloudRender, cloudRenderView;
    public long cloudDepth, cloudDepthView;
    public long apNearScatter, apNearScatterView;
    public long apFarScatter, apFarScatterView;
    public long apFarTransmittance, apFarTransmittanceView;
    public long apFroxelLighting, apFroxelLightingView;
    public long apFroxelAux, apFroxelAuxView;
    public long apTileDepth, apTileDepthView;
    public long apLightsBuffer, apLightClustersBuffer;
    public long nightStarCells, nightStars, nightMilkyWay;
    public long nightStarlightLow, nightStarlightLowView, nightMoon, nightMoonView;

    private NumosRuntime() {
    }

    public synchronized boolean ready() {
        return initialized && shim != null && shim.address() != 0L;
    }

    public boolean failed() {
        return failed;
    }

    /** Initializes the shim once on the game's VkDevice. Returns true when NUMOS is usable. */
    public synchronized boolean ensureReady(RtContext ctx) {
        if (ready()) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            Path root = extractAssets();
            if (root == null) {
                throw new IllegalStateException("NUMOS resources are not bundled in this build");
            }
            Path dll = root.resolve("natives").resolve("numosshim.dll");
            Path spirv = root.resolve("spirv");
            Path nightsky = root.resolve("nightsky");
            lib = NumosLibrary.load(dll);
            arena = Arena.ofConfined();
            try (Arena tmp = Arena.ofConfined()) {
                shim = lib.create(ctx.vk().getPhysicalDevice().address(), ctx.vk().address(),
                        tmp.allocateFrom(spirv.toString()), 4, true);
            }
            if (shim == null || shim.address() == 0L) {
                throw new IllegalStateException("numosshim_create failed: " + lib.lastError());
            }
            frameSegment = arena.allocate(FRAME_SIZE, 8);
            outputsSegment = arena.allocate(OUT_SIZE, 8);
            cameraBytes = lib.cameraSize();
            try (Arena tmp = Arena.ofConfined()) {
                if (!lib.loadNightsky(shim, tmp.allocateFrom(nightsky.toString()))) {
                    CausticaMod.LOGGER.warn("NUMOS rejected the night sky assets: {}", lib.lastError());
                }
            }
            initialized = true;
            CausticaMod.LOGGER.info("NUMOS sky/cloud renderer ready ({} SPIR-V passes, camera block {} bytes)",
                    countSpirv(spirv), cameraBytes);
            return true;
        } catch (Throwable t) {
            failed = true;
            shim = null;
            CausticaMod.LOGGER.error("NUMOS init failed; sky and clouds stay on Caustica's own implementation", t);
            return false;
        }
    }

    public synchronized void shutdown() {
        if (shim != null && shim.address() != 0L && lib != null) {
            try {
                lib.destroy(shim);
            } catch (Throwable t) {
                CausticaMod.LOGGER.warn("NUMOS shutdown failed", t);
            }
        }
        if (arena != null) {
            arena.close();
        }
        arena = null;
        shim = null;
        lib = null;
        initialized = false;
        failed = false;
    }

    public synchronized void setSetting(String key, String value) {
        if (!ready()) {
            return;
        }
        try (Arena tmp = Arena.ofConfined()) {
            if (!lib.setSetting(shim, tmp.allocateFrom(key), tmp.allocateFrom(value))) {
                String message = key + "=" + value + " (" + lib.lastError() + ")";
                if (!message.equals(lastLoggedSettingError)) {
                    lastLoggedSettingError = message;
                    CausticaMod.LOGGER.warn("NUMOS setting rejected: {}", message);
                }
            }
        }
    }

    public void setLinearViewZ(long vkImage, int width, int height) {
        if (ready()) {
            lib.setLinearViewZ(shim, vkImage, width, height);
        }
    }

    /** Writes the camera-relative matrices and camera state, then records NUMOS's pre-scene passes. */
    public boolean beginFrame(long cmd, long frameIndex, float deltaSeconds, boolean cameraCut,
                              boolean worldChanged, int renderW, int renderH, int outputW, int outputH,
                              Matrix4fc worldToView, Matrix4fc viewToProjection,
                              Matrix4fc prevWorldToView, Matrix4fc prevViewToProjection,
                              float jitterX, float jitterY, float nearPlane, boolean rightHanded,
                              float unitsPerMeter, float camRelX, float camRelY, float camRelZ,
                              float fwdX, float fwdY, float fwdZ) {
        if (!ready()) {
            return false;
        }
        MemorySegment f = frameSegment;
        f.set(ValueLayout.JAVA_LONG, F_CMD, cmd);
        f.set(ValueLayout.JAVA_LONG, F_FRAME_INDEX, frameIndex);
        f.set(ValueLayout.JAVA_FLOAT, F_DELTA, deltaSeconds);
        f.set(ValueLayout.JAVA_INT, F_CAMERA_CUT, cameraCut ? 1 : 0);
        f.set(ValueLayout.JAVA_INT, F_WORLD_CHANGED, worldChanged ? 1 : 0);
        f.set(ValueLayout.JAVA_INT, F_INTERIOR, 0);
        f.set(ValueLayout.JAVA_INT, F_RENDER_W, renderW);
        f.set(ValueLayout.JAVA_INT, F_RENDER_H, renderH);
        f.set(ValueLayout.JAVA_INT, F_OUTPUT_W, outputW);
        f.set(ValueLayout.JAVA_INT, F_OUTPUT_H, outputH);
        f.set(ValueLayout.JAVA_FLOAT, F_CAMERA_POS, camRelX);
        f.set(ValueLayout.JAVA_FLOAT, F_CAMERA_POS + 4, camRelY);
        f.set(ValueLayout.JAVA_FLOAT, F_CAMERA_POS + 8, camRelZ);
        f.set(ValueLayout.JAVA_FLOAT, F_CAMERA_FWD, fwdX);
        f.set(ValueLayout.JAVA_FLOAT, F_CAMERA_FWD + 4, fwdY);
        f.set(ValueLayout.JAVA_FLOAT, F_CAMERA_FWD + 8, fwdZ);
        writeMatrix(f, F_WORLD_TO_VIEW, worldToView);
        writeMatrix(f, F_VIEW_TO_PROJ, viewToProjection);
        writeMatrix(f, F_PREV_WORLD_TO_VIEW, prevWorldToView);
        writeMatrix(f, F_PREV_VIEW_TO_PROJ, prevViewToProjection);
        f.set(ValueLayout.JAVA_FLOAT, F_NEAR, nearPlane);
        f.set(ValueLayout.JAVA_FLOAT, F_JITTER_X, jitterX);
        f.set(ValueLayout.JAVA_FLOAT, F_JITTER_Y, jitterY);
        f.set(ValueLayout.JAVA_INT, F_RIGHT_HANDED, rightHanded ? 1 : 0);
        f.set(ValueLayout.JAVA_FLOAT, F_UNITS_PER_METER, unitsPerMeter);
        f.set(ValueLayout.JAVA_LONG, F_OPAQUE_TLAS, 0L);
        return lib.beginFrame(shim, f);
    }

    public boolean dispatchPostDepth() {
        return ready() && lib.dispatchPostDepth(shim);
    }

    public void endFrame() {
        if (ready()) {
            lib.endFrame(shim);
        }
    }

    /** Reads the current outputs into the cached fields. Returns false when no args are available. */
    public boolean readOutputs() {
        if (!ready() || !lib.outputs(shim, outputsSegment)) {
            return false;
        }
        MemorySegment o = outputsSegment;
        radianceScale = o.get(ValueLayout.JAVA_FLOAT, O_RADIANCE_SCALE);
        argsSize = o.get(ValueLayout.JAVA_INT, O_ARGS_SIZE);
        argsAddress = o.get(ValueLayout.JAVA_LONG, O_ARGS);
        cloudCompositeActive = o.get(ValueLayout.JAVA_INT, O_CLOUD_ACTIVE) != 0;
        transmittanceLut = o.get(ValueLayout.JAVA_LONG, O_TRANSMITTANCE);
        transmittanceLutView = o.get(ValueLayout.JAVA_LONG, O_TRANSMITTANCE + 8);
        multiscatteringLut = o.get(ValueLayout.JAVA_LONG, O_MULTISCATTERING);
        multiscatteringLutView = o.get(ValueLayout.JAVA_LONG, O_MULTISCATTERING + 8);
        skyViewLut = o.get(ValueLayout.JAVA_LONG, O_SKY_VIEW);
        skyViewLutView = o.get(ValueLayout.JAVA_LONG, O_SKY_VIEW + 8);
        cloudSkyTransmittanceLut = o.get(ValueLayout.JAVA_LONG, O_CLOUD_SKY_TRANS);
        cloudSkyTransmittanceLutView = o.get(ValueLayout.JAVA_LONG, O_CLOUD_SKY_TRANS + 8);
        cloudShadowMap = o.get(ValueLayout.JAVA_LONG, O_CLOUD_SHADOW_MAP);
        cloudShadowMapView = o.get(ValueLayout.JAVA_LONG, O_CLOUD_SHADOW_MAP + 8);
        cloudSecondaryLut = o.get(ValueLayout.JAVA_LONG, O_CLOUD_SECONDARY);
        cloudSecondaryLutView = o.get(ValueLayout.JAVA_LONG, O_CLOUD_SECONDARY + 8);
        cloudRender = o.get(ValueLayout.JAVA_LONG, O_CLOUD_RENDER);
        cloudRenderView = o.get(ValueLayout.JAVA_LONG, O_CLOUD_RENDER + 8);
        cloudDepth = o.get(ValueLayout.JAVA_LONG, O_CLOUD_DEPTH);
        cloudDepthView = o.get(ValueLayout.JAVA_LONG, O_CLOUD_DEPTH + 8);
        apNearScatter = o.get(ValueLayout.JAVA_LONG, O_AP_NEAR_SCATTER);
        apNearScatterView = o.get(ValueLayout.JAVA_LONG, O_AP_NEAR_SCATTER + 8);
        apFarScatter = o.get(ValueLayout.JAVA_LONG, O_AP_FAR_SCATTER);
        apFarScatterView = o.get(ValueLayout.JAVA_LONG, O_AP_FAR_SCATTER + 8);
        apFarTransmittance = o.get(ValueLayout.JAVA_LONG, O_AP_FAR_TRANS);
        apFarTransmittanceView = o.get(ValueLayout.JAVA_LONG, O_AP_FAR_TRANS + 8);
        apFroxelLighting = o.get(ValueLayout.JAVA_LONG, O_AP_FROXEL_LIGHTING);
        apFroxelLightingView = o.get(ValueLayout.JAVA_LONG, O_AP_FROXEL_LIGHTING + 8);
        apFroxelAux = o.get(ValueLayout.JAVA_LONG, O_AP_FROXEL_AUX);
        apFroxelAuxView = o.get(ValueLayout.JAVA_LONG, O_AP_FROXEL_AUX + 8);
        apTileDepth = o.get(ValueLayout.JAVA_LONG, O_AP_TILE_DEPTH);
        apTileDepthView = o.get(ValueLayout.JAVA_LONG, O_AP_TILE_DEPTH + 8);
        apLightsBuffer = o.get(ValueLayout.JAVA_LONG, O_AP_LIGHTS);
        apLightClustersBuffer = o.get(ValueLayout.JAVA_LONG, O_AP_CLUSTERS);
        nightStarCells = o.get(ValueLayout.JAVA_LONG, O_NIGHT_STAR_CELLS);
        nightStars = o.get(ValueLayout.JAVA_LONG, O_NIGHT_STARS);
        nightMilkyWay = o.get(ValueLayout.JAVA_LONG, O_NIGHT_MILKY_WAY);
        nightStarlightLow = o.get(ValueLayout.JAVA_LONG, O_NIGHT_STARLIGHT_LOW);
        nightStarlightLowView = o.get(ValueLayout.JAVA_LONG, O_NIGHT_STARLIGHT_LOW + 8);
        nightMoon = o.get(ValueLayout.JAVA_LONG, O_NIGHT_MOON);
        nightMoonView = o.get(ValueLayout.JAVA_LONG, O_NIGHT_MOON + 8);
        return argsAddress != 0L && argsSize > 0;
    }

    public int cameraBytes() {
        return cameraBytes;
    }

    public void copyCameraTo(MemorySegment dst) {
        if (ready()) {
            lib.copyCamera(shim, dst, cameraBytes);
        }
    }

    /** True when every NUMOS output the bridge shader binds is present for this frame. */
    public boolean outputsComplete(boolean wantClouds) {
        boolean base = transmittanceLutView != 0L && multiscatteringLutView != 0L && skyViewLutView != 0L
                && cloudSkyTransmittanceLutView != 0L && cloudShadowMapView != 0L && cloudSecondaryLutView != 0L;
        if (!wantClouds) {
            return base;
        }
        return base && cloudRenderView != 0L && cloudDepthView != 0L && apNearScatterView != 0L
                && apFarScatterView != 0L && apFarTransmittanceView != 0L && apFroxelAuxView != 0L
                && apTileDepthView != 0L && apLightsBuffer != 0L && apLightClustersBuffer != 0L;
    }

    private void writeMatrix(MemorySegment f, int offset, Matrix4fc m) {
        m.get(matrixScratch);
        for (int i = 0; i < 16; i++) {
            f.set(ValueLayout.JAVA_FLOAT, offset + (long) i * 4L, matrixScratch[i]);
        }
    }

    // ---- Bundled resource extraction ----

    private static Path extractAssets() throws Exception {
        Path root = FabricLoader.getInstance().getGameDir().resolve("caustica-numos");
        Path natives = root.resolve("natives");
        Path spirv = root.resolve("spirv");
        Path nightsky = root.resolve("nightsky");
        Files.createDirectories(natives);
        Files.createDirectories(spirv);
        Files.createDirectories(nightsky);
        boolean[] found = new boolean[1];
        Path code = Path.of(NumosRuntime.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        if (Files.isRegularFile(code)) {
            try (ZipFile zip = new ZipFile(code.toFile())) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (entry.isDirectory() || !name.startsWith("caustica/numos/")) {
                        continue;
                    }
                    String rel = name.substring("caustica/numos/".length());
                    Path dst;
                    if (rel.startsWith("spirv/")) {
                        dst = root.resolve(rel);
                        found[0] = true;
                    } else if (rel.startsWith("nightsky/")) {
                        dst = root.resolve(rel);
                    } else if (rel.endsWith(".txt") || rel.endsWith(".md")) {
                        dst = root.resolve(rel);
                    } else {
                        continue;
                    }
                    if (dst.getParent() != null) {
                        Files.createDirectories(dst.getParent());
                    }
                    try (InputStream in = zip.getInputStream(entry)) {
                        writeIfChanged(in, dst);
                    }
                }
            }
            String shimName = "numosshim.dll";
            String resource = "/caustica/natives/windows-x64/" + shimName;
            try (InputStream in = NumosRuntime.class.getResourceAsStream(resource)) {
                if (in != null) {
                    writeIfChanged(in, natives.resolve(shimName));
                    found[0] = true;
                }
            }
        } else {
            Path dir = code.resolve("caustica").resolve("numos");
            if (Files.isDirectory(dir)) {
                copyTree(dir.resolve("spirv"), spirv);
                copyTree(dir.resolve("nightsky"), nightsky);
                found[0] = Files.isDirectory(spirv);
            }
            Path shimDev = Path.of("build/native/numos_shim/release/numosshim.dll");
            if (Files.isRegularFile(shimDev)) {
                Files.copy(shimDev, natives.resolve("numosshim.dll"), StandardCopyOption.REPLACE_EXISTING);
                found[0] = true;
            }
        }
        return found[0] && Files.isRegularFile(natives.resolve("numosshim.dll")) ? root : null;
    }

    private static void copyTree(Path src, Path dst) throws IOException {
        if (!Files.isDirectory(src)) {
            return;
        }
        try (var stream = Files.walk(src)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                if (Files.isDirectory(p)) {
                    continue;
                }
                Path target = dst.resolve(src.relativize(p).toString());
                if (target.getParent() != null) {
                    Files.createDirectories(target.getParent());
                }
                try (InputStream in = Files.newInputStream(p)) {
                    writeIfChanged(in, target);
                }
            }
        }
    }

    private static void writeIfChanged(InputStream in, Path dst) throws IOException {
        byte[] bytes = in.readAllBytes();
        if (Files.isRegularFile(dst) && Files.size(dst) == bytes.length) {
            return;
        }
        Files.write(dst, bytes);
    }

    private static int countSpirv(Path spirv) {
        try (var stream = Files.list(spirv)) {
            return (int) stream.filter(p -> p.getFileName().toString().endsWith(".spv")).count();
        } catch (IOException e) {
            return 0;
        }
    }
}
