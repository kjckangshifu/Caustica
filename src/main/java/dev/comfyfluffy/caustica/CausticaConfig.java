package dev.comfyfluffy.caustica;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.file.CommentedFileConfig;
import com.electronwill.nightconfig.core.file.FileNotFoundAction;
import com.electronwill.nightconfig.toml.TomlFormat;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.DoubleUnaryOperator;
import java.util.function.IntUnaryOperator;
import java.util.function.UnaryOperator;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Central mutable runtime configuration. Each setting resolves its value, in order of precedence, from a
 * {@code -Dcaustica.*} system property, then the {@code config/caustica.toml} file, then a hardcoded
 * default. The settings UI and any other code call the same {@code set(...)} methods, and {@link #save()}
 * writes the current values back to the TOML file.
 *
 * <p>The system property namespace ({@code caustica.rt.foo}) and the TOML layout are independent: the file
 * uses real nested tables (e.g. {@code [omm]} with a {@code subdivision} key) grouped for readability, while
 * the property namespace stays flat and dotted for convenient one-off {@code -D} overrides.
 */
public final class CausticaConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("Caustica");
    private static final List<RuntimeSetting<?>> SETTINGS = new CopyOnWriteArrayList<>();

    private static final Path CONFIG_PATH = resolveConfigPath();
    private static final CommentedFileConfig FILE = loadFile(CONFIG_PATH);

    private CausticaConfig() {
    }

    public static List<RuntimeSetting<?>> settings() {
        return List.copyOf(SETTINGS);
    }

    public static Path configPath() {
        return CONFIG_PATH;
    }

    public static void reloadFromSystemProperties() {
        for (RuntimeSetting<?> setting : SETTINGS) {
            setting.reloadFromSystemProperties();
        }
    }

    /**
     * Forces every settings holder to class-initialize so all settings are registered (and have applied
     * their file values). Call before {@link #save()} to write a complete file, and once at startup so the
     * file round-trips the full surface even for settings the renderer has not touched yet.
     */
    public static void ensureRegistered() {
        @SuppressWarnings("unused")
        Object[] touch = {
            Rt.ENABLED, Rt.Composite.SPP, Rt.Composite.MAX_BOUNCES, Rt.Terrain.ASYNC_DISPATCH_PER_PASS, Rt.Omm.ENABLED,
            Rt.Entities.ENABLED, Rt.Entities.GLOW_ENABLED, Rt.EntityTextures.MAX_TEXTURES, Rt.Denoiser.MODE,
            Rt.Nrd.DIFFUSE_PREPASS_BLUR_RADIUS, Rt.Nrd.SPECULAR_PREPASS_BLUR_RADIUS, Rt.Nrd.MAX_BLUR_RADIUS,
            Rt.Nrd.MAX_ACCUMULATED_FRAMES, Rt.Fg.ENABLED,
            Rt.Reflex.ENABLED, Rt.Exposure.MODE, Rt.Tonemap.GAMMA,
            Rt.Grade.ENABLED, Rt.Grade.CONTRAST, Rt.Grade.SATURATION, Rt.Grade.VIGNETTE,
            Rt.Atmosphere.ENABLED, Rt.Atmosphere.DENSITY, Rt.Atmosphere.SCALE_HEIGHT,
            Rt.Atmosphere.ANISOTROPY, Rt.Atmosphere.SUN_SCATTER, Rt.Atmosphere.SKY_SCATTER,
            Rt.Atmosphere.SHAFTS, Rt.Atmosphere.LOCAL_LIGHT,
            Rt.Numos.ENABLED, Rt.Numos.SKY, Rt.Numos.CLOUDS, Rt.Numos.BRIGHTNESS,
            Rt.Numos.CLOUD_COVERAGE, Rt.Numos.CLOUD_DENSITY, Rt.Numos.CLOUD_ALTITUDE, Rt.Numos.CLOUD_SHADOW,
            Rt.Wind.ENABLED, Rt.Wind.STRENGTH, Rt.Wind.SPEED,
            Rt.Weather.ENABLED, Rt.Weather.WETNESS, Rt.Weather.PUDDLES, Rt.Weather.FOG, Rt.Weather.CLOUDS,
            Rt.Lss.ENABLED, Rt.Lss.PRECIPITATION, Rt.Lss.PRECIPITATION_AMOUNT,
            Rt.Lss.PRECIPITATION_RANGE, Rt.Lss.LIGHTNING,
            Rt.FrameStats.ENABLED,
            Rt.Screenshots.EXR_ENABLED, Rt.Hdr.ENABLED, Ngx.PATH,
            Rt.Diagnostics.GPU_CRASH_DUMPS, Rt.Diagnostics.HEAVY_CRASH_DIAGNOSTICS, Rt.Diagnostics.TEST_GPU_CRASH,
        };
    }

    /** Writes the default config file if it does not exist yet. */
    public static void saveIfMissing() {
        ensureRegistered();
        if (FILE.valueMap().isEmpty()) {
            save();
        }
    }

    /** Serializes all registered settings to the TOML config file. */
    public static synchronized void save() {
        ensureRegistered();
        writeComments();
        for (RuntimeSetting<?> setting : SETTINGS) {
            setting.writeToFile(FILE);
        }
        FILE.save();
    }

    private static void writeComments() {
        FILE.setComment("enabled",
                " Caustica ray-tracing settings. A matching -Dcaustica.* system property overrides a value here.");
        FILE.setComment("terrain",
                " Controls terrain loading. Higher limits can load terrain faster but use more CPU and GPU time.");
        FILE.setComment("frame-generation",
                " DLSS Frame Generation. Requires supported NVIDIA hardware and drivers.\n"
                        + " multi-frame-count sets generated frames per rendered frame (1 = 2x, 2 = 3x, ...).\n"
                        + " 0 selects dynamic MFG, which reserves the maximum multiplier up front and only\n"
                        + " adjusts the generated frame count per frame afterwards. dynamic-target-fps sets\n"
                        + " the dynamic target (0 = display refresh rate; ignored while V-Sync is on).");
        FILE.setComment("reflex",
                " NVIDIA Reflex. Requires supported NVIDIA hardware and drivers.\n"
                        + " minimum-interval-us controls frame limiting; 0 disables the limit.");
        FILE.setComment("denoiser",
                " Denoiser for the ray-traced scene (mode):\n"
                        + " 0 = DLSS Ray Reconstruction (denoise + upscale in one pass)\n"
                        + " 1 = NVIDIA NRD (REBLUR diffuse + specular, SIGMA shadows) on the DLSS Super Resolution path\n"
                        + " 2 = off (DLSS Super Resolution upscales the raw trace)");
        FILE.setComment("nrd",
                " REBLUR tuning used when denoiser.mode = 1. Prepass blur radii (pixels) rebuild skipped\n"
                        + " diffuse/specular lobes spatially; max-blur-radius is the base spatial radius before\n"
                        + " history converges; max-accumulated-frames caps temporal accumulation. Lower values\n"
                        + " keep block edges sharper, higher values suppress more noise.");
        FILE.setComment("lights",
                " Controls direct lighting from glowing blocks such as torches, glowstone, and lava.\n"
                        + " Set ris-candidates to 0 to disable it. stats, dump, and dump-radius are debugging options.");
        FILE.setComment("tonemap",
                " Controls the final image. gamma: 1 is neutral; lower values brighten midtones.");
        FILE.setComment("grade",
                " Photographic grade applied before the look transform: contrast is a power curve around\n"
                        + " 18% grey, saturation scales chroma about luminance, and vignette darkens the frame\n"
                        + " corners. Tints are authored in the look package. Defaults come from the look package.");
        FILE.setComment("atmosphere",
                " Analytic height fog along the primary camera ray: density is extinction per block at sea\n"
                        + " level, scale-height its e-folding height in blocks, anisotropy the Henyey-Greenstein\n"
                        + " forward scattering, sun-scatter and sky-scatter scale the direct and ambient in-scatter,\n"
                        + " and shafts (0..1) sets how strongly shadow rays along the view ray carve light shafts.\n"
                        + " local-light scales single scattering from torches, lava and other glowing blocks\n"
                        + " in the fog (0 disables it). Defaults come from the look package; enabled=false\n"
                        + " turns the fog off.");
        FILE.setComment("weather",
                " Rain and snow coupling. wetness scales surface darkening/gloss and snow accumulation,\n"
                        + " puddles sets how much rain pools on exposed flat ground, and fog/clouds scale how\n"
                        + " strongly local precipitation thickens fog and overcast clouds. enabled=false turns\n"
                        + " the whole weather response off.");
        FILE.setComment("lss",
                " LSS effects (VK_NV_ray_tracing_linear_swept_spheres). When supported by the GPU,\n"
                        + " falling rain is drawn as thin capsule primitives and snow as small spheres\n"
                        + " intersected by the hardware instead of camera-facing quads, lightning bolts are\n"
                        + " emissive capsule chains that light the scene, and the fishing line is a hardware\n"
                        + " capsule. enabled is the master switch (the fishing line follows it); precipitation\n"
                        + " toggles rain/snow, amount scales how many particles spawn with the weather\n"
                        + " intensity, range the radius in blocks of the camera-centred volume they spawn in,\n"
                        + " and lightning the emissive bolts. On devices without the extension the vanilla-style\n"
                        + " billboard paths render regardless.");
        FILE.setComment("numos",
                " Physically based sky and volumetric clouds.\n"
                        + " enabled replaces Caustica's analytic sky with a physically based sky and\n"
                        + " composites ray-marched volumetric clouds over the scene; sky and clouds select\n"
                        + " which halves run. brightness scales sky radiance into Caustica's scene units\n"
                        + " (raise it if the sky looks dim next to the lit world). cloud-coverage (0..1) is\n"
                        + " the mean sky cover, cloud-density the optical thickness of the cloud layer and\n"
                        + " cloud-altitude its base height in kilometres. cloud-shadow scales how much cloud\n"
                        + " occlusion darkens direct sunlight (1 = full, 0 = no cloud shadows).");
        FILE.setComment("diagnostics",
                " Crash diagnostics. gpu-crash-dumps writes Nsight Aftermath .nv-gpudmp and .json files to the\n"
                        + " game directory on device loss (open the .nv-gpudmp in Nsight Graphics).\n"
                        + " heavy-crash-diagnostics adds driver resource tracking, automatic checkpoints, shader\n"
                        + " debug info and shader error reporting: much slower, only for chasing a live crash.\n"
                        + " test-gpu-crash deliberately hangs the GPU once to verify the crash dump pipeline\n"
                        + " (device lost; enable only for testing, then turn it back off).");
        FILE.setComment("exposure",
                " Controls automatic exposure. manual-ev sets exposure in manual mode and adjusts it in auto mode.\n"
                        + " adapt-darken and adapt-brighten control adjustment speed in seconds.\n"
                        + " sky-weight-cap and emissive-weight-cap limit how much bright areas affect exposure.");
        FILE.setComment("hdr",
                " HDR display output. Requires operating system and display support.\n"
                        + " ui-nits controls UI brightness; peak-nits must be 500, 1000, 2000, or 4000.");
        FILE.setComment("screenshots",
                " exr-enabled saves an ACEScg EXR beside the normal F2 PNG while ray tracing is active.");
    }

    private static Path resolveConfigPath() {
        try {
            return FabricLoader.getInstance().getConfigDir().resolve("caustica.toml");
        } catch (Throwable t) {
            return Path.of("config", "caustica.toml");
        }
    }

    private static CommentedFileConfig loadFile(Path path) {
        CommentedFileConfig config = CommentedFileConfig.builder(path, TomlFormat.instance())
                .onFileNotFound(FileNotFoundAction.CREATE_EMPTY)
                .preserveInsertionOrder()
                .sync()
                .build();
        try {
            config.load();
        } catch (Exception e) {
            LOGGER.warn("Failed to read Caustica config {}: {}", path, e.toString());
        }
        return config;
    }

    private static Boolean fileBoolean(String tomlPath) {
        return FILE.contains(tomlPath) ? FILE.<Boolean>get(tomlPath) : null;
    }

    private static Number fileNumber(String tomlPath) {
        return FILE.contains(tomlPath) ? FILE.<Number>get(tomlPath) : null;
    }

    private static String fileString(String tomlPath) {
        return FILE.contains(tomlPath) ? FILE.<String>get(tomlPath) : null;
    }

    public interface RuntimeSetting<T> {
        /** The {@code -Dcaustica.*} system property name that overrides this setting. */
        String key();

        /** The dotted path of this setting inside the nested {@code config/caustica.toml} tables. */
        String tomlPath();

        T defaultValue();

        T get();

        void set(T value);

        void reloadFromSystemProperties();

        /** Writes this setting's current value into the given config at {@link #tomlPath()}. */
        void writeToFile(CommentedConfig config);
    }

    public static final class BooleanSetting implements RuntimeSetting<Boolean> {
        private final String key;
        private final String tomlPath;
        private final boolean defaultValue;
        private volatile boolean value;

        private BooleanSetting(String key, String tomlPath, boolean defaultValue) {
            this.key = key;
            this.tomlPath = tomlPath;
            this.defaultValue = defaultValue;
            this.value = resolveInitial();
            SETTINGS.add(this);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String tomlPath() {
            return tomlPath;
        }

        @Override
        public Boolean defaultValue() {
            return defaultValue;
        }

        @Override
        public Boolean get() {
            return value;
        }

        public boolean value() {
            return value;
        }

        @Override
        public void set(Boolean value) {
            this.value = value != null ? value : defaultValue;
        }

        @Override
        public void reloadFromSystemProperties() {
            set(Boolean.parseBoolean(System.getProperty(key, Boolean.toString(defaultValue))));
        }

        @Override
        public void writeToFile(CommentedConfig config) {
            config.set(tomlPath, value);
        }

        private boolean resolveInitial() {
            String prop = System.getProperty(key);
            if (prop != null) {
                return Boolean.parseBoolean(prop.trim());
            }
            Boolean fromFile = fileBoolean(tomlPath);
            return fromFile != null ? fromFile : defaultValue;
        }
    }

    public static final class IntSetting implements RuntimeSetting<Integer> {
        private final String key;
        private final String tomlPath;
        private final int defaultValue;
        private final IntUnaryOperator sanitize;
        private volatile int value;

        private IntSetting(String key, String tomlPath, int defaultValue, IntUnaryOperator sanitize) {
            this.key = key;
            this.tomlPath = tomlPath;
            this.defaultValue = sanitize.applyAsInt(defaultValue);
            this.sanitize = sanitize;
            this.value = resolveInitial();
            SETTINGS.add(this);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String tomlPath() {
            return tomlPath;
        }

        @Override
        public Integer defaultValue() {
            return defaultValue;
        }

        @Override
        public Integer get() {
            return value;
        }

        public int value() {
            return value;
        }

        @Override
        public void set(Integer value) {
            this.value = sanitize.applyAsInt(value != null ? value : defaultValue);
        }

        @Override
        public void reloadFromSystemProperties() {
            String prop = System.getProperty(key);
            if (prop == null) {
                this.value = defaultValue;
                return;
            }
            try {
                this.value = sanitize.applyAsInt(Integer.parseInt(prop.trim()));
            } catch (NumberFormatException e) {
                this.value = defaultValue;
            }
        }

        @Override
        public void writeToFile(CommentedConfig config) {
            config.set(tomlPath, value);
        }

        private int resolveInitial() {
            String prop = System.getProperty(key);
            if (prop != null) {
                try {
                    return sanitize.applyAsInt(Integer.parseInt(prop.trim()));
                } catch (NumberFormatException e) {
                    return defaultValue;
                }
            }
            Number fromFile = fileNumber(tomlPath);
            return fromFile != null ? sanitize.applyAsInt(fromFile.intValue()) : defaultValue;
        }
    }

    public static final class FloatSetting implements RuntimeSetting<Float> {
        private final String key;
        private final String tomlPath;
        private final float defaultValue;
        // Maps a raw external number (system property, file, or the constructor's raw default) into the
        // stored value domain, e.g. degrees -> radians.
        private final DoubleUnaryOperator inputTransform;
        // Inverse of inputTransform: maps the stored value domain back to the raw external domain (e.g.
        // radians -> degrees) for writeToFile, so a value round-trips through the file unchanged instead
        // of having inputTransform re-applied to an already-transformed number on the next load.
        private final DoubleUnaryOperator outputTransform;
        // Idempotent guard on a value-domain number (clamp / finite check); safe to apply to any source.
        private final DoubleUnaryOperator valueClamp;
        private volatile float value;

        private FloatSetting(String key, String tomlPath, float rawDefault, DoubleUnaryOperator inputTransform,
                             DoubleUnaryOperator outputTransform, DoubleUnaryOperator valueClamp) {
            this.key = key;
            this.tomlPath = tomlPath;
            this.inputTransform = inputTransform;
            this.outputTransform = outputTransform;
            this.valueClamp = valueClamp;
            this.defaultValue = (float) valueClamp.applyAsDouble(inputTransform.applyAsDouble(rawDefault));
            this.value = resolveInitial();
            SETTINGS.add(this);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String tomlPath() {
            return tomlPath;
        }

        @Override
        public Float defaultValue() {
            return defaultValue;
        }

        @Override
        public Float get() {
            return value;
        }

        public float value() {
            return value;
        }

        @Override
        public void set(Float value) {
            if (value == null) {
                this.value = defaultValue;
            } else {
                this.value = (float) valueClamp.applyAsDouble(inputTransform.applyAsDouble(value));
            }
        }

        @Override
        public void reloadFromSystemProperties() {
            String prop = System.getProperty(key);
            if (prop == null) {
                this.value = defaultValue;
                return;
            }
            try {
                this.value = (float) valueClamp.applyAsDouble(inputTransform.applyAsDouble(Double.parseDouble(prop.trim())));
            } catch (NumberFormatException e) {
                this.value = defaultValue;
            }
        }

        @Override
        public void writeToFile(CommentedConfig config) {
            // Round-trip through Float.toString() so the file gets the shortest decimal that reproduces
            // this float (e.g. "0.6"), not outputTransform's raw double with float's binary noise spelled
            // out to 17 digits (e.g. 0.6000000487130328).
            float raw = (float) outputTransform.applyAsDouble(value);
            config.set(tomlPath, Double.parseDouble(Float.toString(raw)));
        }

        private float resolveInitial() {
            String prop = System.getProperty(key);
            if (prop != null) {
                try {
                    return (float) valueClamp.applyAsDouble(inputTransform.applyAsDouble(Double.parseDouble(prop.trim())));
                } catch (NumberFormatException e) {
                    return defaultValue;
                }
            }
            Number fromFile = fileNumber(tomlPath);
            if (fromFile == null) {
                return defaultValue;
            }
            return (float) valueClamp.applyAsDouble(inputTransform.applyAsDouble(fromFile.doubleValue()));
        }
    }

    public static final class StringSetting implements RuntimeSetting<String> {
        private final String key;
        private final String tomlPath;
        private final String defaultValue;
        private final UnaryOperator<String> sanitize;
        private volatile String value;

        private StringSetting(String key, String tomlPath, String defaultValue, UnaryOperator<String> sanitize) {
            this.key = key;
            this.tomlPath = tomlPath;
            this.defaultValue = sanitize.apply(defaultValue);
            this.sanitize = sanitize;
            this.value = resolveInitial();
            SETTINGS.add(this);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String tomlPath() {
            return tomlPath;
        }

        @Override
        public String defaultValue() {
            return defaultValue;
        }

        @Override
        public String get() {
            return value;
        }

        @Override
        public void set(String value) {
            this.value = sanitize.apply(value != null ? value : defaultValue);
        }

        @Override
        public void reloadFromSystemProperties() {
            set(System.getProperty(key, defaultValue));
        }

        @Override
        public void writeToFile(CommentedConfig config) {
            config.set(tomlPath, value);
        }

        private String resolveInitial() {
            String prop = System.getProperty(key);
            if (prop != null) {
                return sanitize.apply(prop);
            }
            String fromFile = fileString(tomlPath);
            return sanitize.apply(fromFile != null ? fromFile : defaultValue);
        }
    }

    public static final class OptionalStringSetting implements RuntimeSetting<String> {
        private final String key;
        private final String tomlPath;
        private volatile String value;

        private OptionalStringSetting(String key, String tomlPath) {
            this.key = key;
            this.tomlPath = tomlPath;
            this.value = resolveInitial();
            SETTINGS.add(this);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String tomlPath() {
            return tomlPath;
        }

        @Override
        public String defaultValue() {
            return null;
        }

        @Override
        public String get() {
            return value;
        }

        @Override
        public void set(String value) {
            this.value = value;
        }

        @Override
        public void reloadFromSystemProperties() {
            this.value = System.getProperty(key);
        }

        @Override
        public void writeToFile(CommentedConfig config) {
            if (value != null) {
                config.set(tomlPath, value);
            } else {
                config.remove(tomlPath);
            }
        }

        private String resolveInitial() {
            String prop = System.getProperty(key);
            return prop != null ? prop : fileString(tomlPath);
        }
    }

    public static final class Rt {
        public static final BooleanSetting ENABLED = bool("caustica.rt", "enabled", true);
        public static final IntSetting WORKER_THREADS =
                intAtLeast("caustica.rt.workerThreads", "worker-threads", defaultWorkerThreads(), 1);

        private Rt() {
        }

        public static final class Composite {
            public static final IntSetting DEBUG_VIEW = intValue("caustica.rt.debugView", "composite.debug-view", 0);
            public static final IntSetting SPP = intAtLeast("caustica.rt.spp", "composite.spp", 1, 1);
            public static final IntSetting MAX_BOUNCES =
                    clampedInt("caustica.rt.maxBounces", "composite.max-bounces", 4, 2, 8);
            public static final BooleanSetting WATER_WAVES =
                    bool("caustica.rt.waterWaves", "composite.water-waves", true);
            // Sun/moon angular radii and the noon south tilt moved into the versioned look package
            // (look.json "sky"): they shape the sky alongside the exposure curve, the LMT and the
            // photometric anchors that were already authored there, and splitting them across two
            // sources meant a package could not fully describe its own look.
            public static final FloatSetting JITTER_SIGN_X =
                    finiteFloat("caustica.rt.jitterSignX", "composite.jitter-sign-x", 1.0f);
            public static final FloatSetting JITTER_SIGN_Y =
                    finiteFloat("caustica.rt.jitterSignY", "composite.jitter-sign-y", -1.0f);

            private Composite() {
            }
        }

        public static final class Terrain {
            // External keys retain their historical "per-tick" names for config compatibility; terrain
            // streaming is render-pass driven and these Java names reflect the actual scheduling unit.
            public static final IntSetting ASYNC_DISPATCH_PER_PASS =
                    intAtLeast("caustica.rt.asyncDispatchPerTick", "terrain.async-dispatch-per-tick", 32, 0);
            public static final IntSetting COMPLETION_RESULTS_PER_PASS =
                    intAtLeast("caustica.rt.sectionResultsPerTick", "terrain.section-results-per-tick", 32, 0);
            public static final IntSetting MAX_INFLIGHT_SECTIONS =
                    intAtLeast("caustica.rt.maxInflightSections", "terrain.max-inflight-sections", 32, 0);
            public static final IntSetting SECTION_TABLE_INITIAL_CAPACITY =
                    intAtLeast("caustica.rt.sectionTableInitialCapacity", "terrain.section-table-initial-capacity", 512, 1);
            public static final IntSetting REBASE_DISTANCE_BLOCKS =
                    intAtLeast("caustica.rt.rebaseDistanceBlocks", "terrain.rebase-distance-blocks", 128, 0);
            public static final BooleanSetting BLAS_COMPACTION =
                    bool("caustica.rt.blasCompaction", "terrain.blas-compaction", true);

            private Terrain() {
            }
        }

        /** RIS block-emitter lights. {@code ris-candidates = 0} disables everything. */
        public static final class Lights {
            public static final IntSetting RIS_CANDIDATES =
                    intAtLeast("caustica.rt.risCandidates", "lights.ris-candidates", 8, 0);
            public static final FloatSetting MIN_FILL_RATIO =
                    finiteFloat("caustica.rt.lightMinFillRatio", "lights.min-fill-ratio", 0.25f);
            public static final BooleanSetting STATS = bool("caustica.rt.lightStats", "lights.stats", false);
            public static final BooleanSetting DUMP = bool("caustica.rt.lightDump", "lights.dump", false);
            public static final IntSetting DUMP_RADIUS =
                    intAtLeast("caustica.rt.lightDumpRadius", "lights.dump-radius", 12, 1);

            private Lights() {
            }
        }

        public static final class Omm {
            public static final BooleanSetting ENABLED = bool("caustica.rt.omm", "omm.enabled", true);
            public static final IntSetting SUBDIVISION =
                    clampedInt("caustica.rt.ommSubdivision", "omm.subdivision", 4, 0, 6);
            public static final BooleanSetting STATS = bool("caustica.rt.ommStats", "omm.stats", false);

            private Omm() {
            }
        }

        public static final class Entities {
            public static final BooleanSetting ENABLED = bool("caustica.rt.entities", "entities.enabled", true);
            public static final BooleanSetting PARTICLES_ENABLED =
                    bool("caustica.rt.particles", "particles.enabled", true);
            public static final BooleanSetting GLOW_ENABLED =
                    bool("caustica.rt.glow", "entities.glow.enabled", true);
            public static final BooleanSetting NAME_TAGS_ENABLED =
                    bool("caustica.rt.nameTags", "entities.name-tags.enabled", true);
            /** Debug-only: render each model submission twice and require bitwise-identical CPU captures. */
            public static final BooleanSetting CAPTURE_PARITY =
                    bool("caustica.rt.entityCaptureParity", "entities.debug.capture-parity", false);
            public static final IntSetting MAX_ORDINARY_ENTITIES =
                    intAtLeast("caustica.rt.maxOrdinaryEntities", "entities.max-ordinary-entities", 1024, 0);
            public static final IntSetting MAX_BLOCK_ENTITIES =
                    intAtLeast("caustica.rt.maxBlockEntities", "entities.block-entities.max-entities", 1024, 0);
            public static final IntSetting MAX_PARTICLES =
                    intAtLeast("caustica.rt.maxParticles", "particles.max-particles", 1024, 0);
            public static final IntSetting BE_VIEW_CHUNKS =
                    intAtLeast("caustica.rt.beViewChunks", "entities.block-entities.view-chunks", 8, 0);
            public static final IntSetting BE_BUILDS_PER_FRAME =
                    intAtLeast("caustica.rt.beBuildsPerFrame", "entities.block-entities.builds-per-frame", 64, 0);
            public static final BooleanSetting REFIT_ENABLED =
                    bool("caustica.rt.entityRefit", "entities.refit.enabled", true);

            private Entities() {
            }

            public static int maxEntities() {
                return Math.addExact(Math.addExact(
                        MAX_ORDINARY_ENTITIES.value(), MAX_BLOCK_ENTITIES.value()), MAX_PARTICLES.value());
            }

            public static int entityListCapacity() {
                return Math.max(16, maxEntities());
            }

            public static int entityMapCapacity() {
                // Fastutil expected-size constructors apply their own load-factor headroom.
                return Math.max(16, MAX_ORDINARY_ENTITIES.value());
            }
        }

        public static final class EntityTextures {
            public static final IntSetting MAX_TEXTURES =
                    intAtLeast("caustica.rt.maxEntityTextures", "entities.textures.max-textures", 256, 1);
            public static final BooleanSetting PBR = bool("caustica.rt.entityPbr", "entities.textures.pbr", true);

            private EntityTextures() {
            }
        }

        public static final class Overlay {
            public static final BooleanSetting BLOCK_OUTLINE_ENABLED =
                    bool("caustica.rt.blockOutline", "overlay.block-outline.enabled", true);

            private Overlay() {
            }
        }

        /**
         * Scene denoiser selection. {@link #MODE_RR} uses DLSS Ray Reconstruction (denoise + upscale in one
         * NGX pass); {@link #MODE_NRD} disables Ray Reconstruction and runs NVIDIA Real-Time Denoisers
         * (REBLUR diffuse + specular, plus SIGMA for primary celestial shadows) on the DLSS Super
         * Resolution fallback path before the SR upscale;
         * {@link #MODE_OFF} skips denoising and lets DLSS Super Resolution upscale the raw trace.
         */
        public static final class Denoiser {
            public static final int MODE_RR = 0;
            public static final int MODE_NRD = 1;
            public static final int MODE_OFF = 2;
            public static final List<Integer> MODE_STEPS = List.of(MODE_RR, MODE_NRD, MODE_OFF);
            public static final IntSetting MODE =
                    intChoice("caustica.rt.denoiser", "denoiser.mode", MODE_RR, MODE_STEPS);

            private Denoiser() {
            }
        }

        /**
         * REBLUR tuning used when {@link Denoiser#MODE} selects {@link Denoiser#MODE_NRD}. The defaults are
         * tighter than NRD's generic 1-spp path-tracing preset: Caustica's primary direct lighting is
         * deterministic, so the wide spatial kernels only blur edges. Manual edits require a restart (the
         * settings are copied into the denoiser when the NRD instance is created).
         */
        public static final class Nrd {
            /** Pre-accumulation spatial reuse radius in pixels for skipped diffuse lobes (NRD default 30). */
            public static final FloatSetting DIFFUSE_PREPASS_BLUR_RADIUS =
                    clampedFloat("caustica.rt.nrd.diffusePrepassBlurRadius", "nrd.diffuse-prepass-blur-radius", 8.0f, 0f, 64f);
            /** Pre-accumulation spatial reuse radius in pixels for skipped specular lobes (NRD default 50). */
            public static final FloatSetting SPECULAR_PREPASS_BLUR_RADIUS =
                    clampedFloat("caustica.rt.nrd.specularPrepassBlurRadius", "nrd.specular-prepass-blur-radius", 16.0f, 0f, 64f);
            /** Base (max) spatial denoising radius in pixels before history convergence shrinks it (NRD default 30). */
            public static final FloatSetting MAX_BLUR_RADIUS =
                    clampedFloat("caustica.rt.nrd.maxBlurRadius", "nrd.max-blur-radius", 12.0f, 1f, 64f);
            /** Maximum linearly accumulated frames (NRD default 30). */
            public static final IntSetting MAX_ACCUMULATED_FRAMES =
                    clampedInt("caustica.rt.nrd.maxAccumulatedFrames", "nrd.max-accumulated-frames", 20, 1, 63);

            private Nrd() {
            }
        }

        public static final class DlssRr {
            // NVSDK_NGX_RayReconstruction_Hint_Render_Preset: only Default, D, E and F are usable in DLSS
            // SDK 310.x; the SDK documents the remaining values as removed or reverting to default. E is the
            // latest transformer model (required when a depth-of-field guide is supplied); F is the default
            // RR2 model.
            public static final List<Integer> PRESET_STEPS = List.of(0, 4, 5, 6);
            public static final IntSetting PRESET =
                    intChoice("caustica.rt.dlssRr.preset", "dlss-rr.preset", 0, PRESET_STEPS);

            // NVSDK_NGX_PerfQuality_Value. Per NVIDIA's DLSS-RR programming guide, Ray Reconstruction only
            // supports Performance(0), Balanced(1), Quality(2), Ultra-Performance(3), and DLAA(5) —
            // Ultra Quality(4) is not a valid PerfQualityValue for RR (its optimal-settings query returns a
            // zeroed render size for it) and is deliberately excluded here.
            public static final List<Integer> QUALITY_STEPS = List.of(3, 0, 1, 2, 5);
            public static final IntSetting QUALITY =
                    intChoice("caustica.rt.dlssRr.quality", "dlss-rr.quality", 0, QUALITY_STEPS);

            private DlssRr() {
            }
        }

        /**
         * DLSS Super Resolution, used when the denoiser is not DLSS Ray Reconstruction (or RR is
         * unavailable). Quality is shared with {@link DlssRr#QUALITY}; only the render preset is separate.
         */
        public static final class DlssSr {
            // NVSDK_NGX_DLSS_Hint_Render_Preset values valid in DLSS SDK 310.x: Default(0) lets the SR feature
            // choose its per-mode default, J(10), K(11), L(12) and M(13) are the transformer presets. Older
            // lettered values are removed or deprecated, and later ones revert to the DLL default.
            public static final List<Integer> PRESET_STEPS = List.of(0, 10, 11, 12, 13);
            public static final IntSetting PRESET =
                    intChoice("caustica.rt.dlssSr.preset", "dlss-sr.preset", 0, PRESET_STEPS);

            private DlssSr() {
            }
        }

        /** DLSS Frame Generation. Default off; gated additionally by hardware/driver availability. */
        public static final class Fg {
            public static final BooleanSetting ENABLED = bool("caustica.rt.fg", "frame-generation.enabled", false);
            // 0 selects dynamic generation (target the display refresh rate); positive values are the
            // number of additional generated frames per rendered frame. Dynamic mode keeps the swapchain
            // and the interpolated-frame pool reserved at the maximum multiplier by design, so runtime
            // multiplier changes only alter the generated frame count/index per rendered frame and never
            // rebuild the swapchain or the DLSSG feature.
            public static final IntSetting MULTI_FRAME_COUNT =
                    intAtLeast("caustica.rt.fg.multiFrameCount", "frame-generation.multi-frame-count", 1, 0);
            // Dynamic MFG target in FPS; 0 follows the display refresh rate. Mirrors Streamline's
            // dynamicTargetFrameRate: while V-Sync is on the target always follows the refresh rate.
            public static final IntSetting DYNAMIC_TARGET_FPS =
                    clampedInt("caustica.rt.fg.dynamicTargetFps", "frame-generation.dynamic-target-fps", 0, 0, 500);
            /** Create-time DLSS-G Lite Candidate Blending switch; trades some generated-frame quality for cost. */
            public static final BooleanSetting LITE_CANDIDATE_BLENDING =
                    bool("caustica.rt.fg.liteCandidateBlending", "frame-generation.lite-candidate-blending", false);

            private Fg() {
            }
        }

        /**
         * NVIDIA Reflex ({@code VK_NV_low_latency2}). Default off; gated additionally by device support.
         * The renderer configures the swapchain latency mode, paces frames with {@code vkLatencySleepNV},
         * and emits simulation, render-submit, and present latency markers.
         */
        public static final class Reflex {
            public static final BooleanSetting ENABLED = bool("caustica.rt.reflex", "reflex.enabled", false);
            public static final BooleanSetting LOW_LATENCY_BOOST =
                    bool("caustica.rt.reflex.boost", "reflex.low-latency-boost", false);
            public static final IntSetting MINIMUM_INTERVAL_US =
                    intAtLeast("caustica.rt.reflex.minIntervalUs", "reflex.minimum-interval-us", 0, 0);

            private Reflex() {
            }
        }

        public static final class Exposure {
            // Control points are measured-EV100 : compensation-EV.
            // Rendered median (log) = log2(key) + comp(evScene), so comp IS the rendered offset in EV
            // from the noon reference.
            //
            // Fitted to measured in-game EV100 and the current emissive baseline:
            //   noon sand       +17.45 -> -0.01   renders at key, the reference
            //   noon blue sky   +16.50 -> -0.17
            //   daylight shade   +7.00 -> -1.82
            //   lit night room   +7.00 -> -1.82   (same measured luminance as daylight shade)
            //   night street     +1.50 -> -3.01
            //   starlit sky      -8.00 -> -5.00   (floor)
            // Effective slope is 0.79 / 0.78 / 0.83 across the three segments, compressing 25 EV of
            // scene range to 5.0 EV of rendered difference.
            //
            // Daylight shade and a lit interior at night measure the SAME (~EV 7), so no luminance-only
            // curve can separate them -- what does is the asymmetric temporal adaptation above, which
            // holds a low exposure when you step from noon sun into shade. That is a real limit of this
            // controller, not a tuning miss.
            public static final StringSetting MODE =
                    string("caustica.rt.exposure.mode", "exposure.mode", "auto", Exposure::sanitizeMode);
            public static final FloatSetting MANUAL_EV =
                    clampedFloat("caustica.rt.exposure.manualEv", "exposure.manual-ev",
                            0.0f, -15.0f, 15.0f);
            public static final FloatSetting KEY = exposureScale("caustica.rt.exposure.key", "exposure.key", 0.18f);
            // Bounds on the ABSOLUTE exposure multiplier. Sized from what the curve above actually asks
            // for at the measured scene extremes: -16.9 EV at noon sand, +3.5 EV at the starlit-sky
            // floor. A clamp should be a guard rail, not the controller, so these sit just outside that.
            //
            // max-ev was +10 and blew out the frame: with 13 EV of headroom above what the curve wants,
            // exposure ran away whenever the camera held something very dark, and anything bright
            // entering the frame then arrived pre-blown. +5 keeps 1.5 EV over the curve's own demand.
            //
            // min-ev deliberately does NOT cover a zoomed-in sun (which asks for about -20.8): letting
            // the whole frame go black because the sun is in shot is worse than clamping it. The sky
            // metering cap already bounds the sun's share, so in practice this only engages on a
            // near-full-screen sun.
            /**
             * Adaptation time constants in seconds, applied in EV space by the resolve. Named for what
             * the SCENE did: walking into a dark cave is "darken" (exposure has to rise), stepping back
             * out is "brighten".
             *
             * <p>Asymmetric on purpose, and in the direction human vision actually works — light
             * adaptation takes seconds, dark adaptation takes minutes. Every shipping game compresses
             * that, but keeping the sign right is what makes a sunrise read as a sunrise instead of as a
             * lens. The names describe the scene change, not the inverse movement of the exposure multiplier.
             */
            public static final FloatSetting ADAPT_DARKEN =
                    exposureScale("caustica.rt.exposure.adaptDarken", "exposure.adapt-darken", 2.0f);
            public static final FloatSetting ADAPT_BRIGHTEN =
                    exposureScale("caustica.rt.exposure.adaptBrighten", "exposure.adapt-brighten", 0.4f);
            public static final FloatSetting LOW_PERCENTILE =
                    clampedFloat("caustica.rt.exposure.lowPercentile", "exposure.low-percentile", 0.50f, 0.0f, 1.0f);
            public static final FloatSetting HIGH_PERCENTILE =
                    clampedFloat("caustica.rt.exposure.highPercentile", "exposure.high-percentile", 0.95f, 0.0f, 1.0f);
            public static final IntSetting STRIDE =
                    clampedInt("caustica.rt.exposure.stride", "exposure.stride", 2, 1, 8);
            public static final FloatSetting CENTER_WEIGHT_SIGMA =
                    clampedFloat("caustica.rt.exposure.centerWeightSigma",
                            "exposure.center-weight-sigma", 0.35f, 0.01f, 2.0f);
            public static final FloatSetting CENTER_WEIGHT_FLOOR =
                    clampedFloat("caustica.rt.exposure.centerWeightFloor",
                            "exposure.center-weight-floor", 0.15f, 0.0f, 1.0f);
            public static final FloatSetting SKY_WEIGHT_CAP =
                    clampedFloat("caustica.rt.exposure.skyWeightCap",
                            "exposure.sky-weight-cap", 0.25f, 0.0f, 1.0f);
            public static final FloatSetting EMISSIVE_WEIGHT_CAP =
                    clampedFloat("caustica.rt.exposure.emissiveWeightCap",
                            "exposure.emissive-weight-cap", 0.10f, 0.0f, 1.0f);
            /**
             * Pre-exposure: raygen multiplies scene radiance by the previous frame's exposure before
             * the fp16 write, and the display pass divides it back out, so stored values sit near
             * {@code key} instead of spanning the ~26 EV physical photometric units require. The two
             * cancel algebraically, so <b>toggling this must not change the
             * image</b>; it exists as an A/B switch for exactly that check, and as an escape hatch
             * if DLSS-RR ever proves sensitive to its history being at the previous frame's scale.
             */
            public static final BooleanSetting PRE_EXPOSURE =
                    bool("caustica.rt.exposure.preExposure", "exposure.pre-exposure", true);

            private Exposure() {
            }

            public static float minEv() {
                return dev.comfyfluffy.caustica.rt.RtLookPackage.current().exposure().minEv();
            }

            public static float maxEv() {
                return dev.comfyfluffy.caustica.rt.RtLookPackage.current().exposure().maxEv();
            }

            public static String curve() {
                return dev.comfyfluffy.caustica.rt.RtLookPackage.current().exposure().curve();
            }

            /**
             * Sanity bound on an exposure multiplier, not an artistic one. It must remain below the
             * 3.8e-6 multiplier requested by {@code -18 EV}; min-ev/max-ev provides the artistic bound.
             */
            public static float clampScale(float value) {
                return Math.clamp(value, 1.0e-8f, 1.0e8f);
            }

            private static String sanitizeMode(String value) {
                if ("auto".equalsIgnoreCase(value)) {
                    return "auto";
                }
                if ("manual".equalsIgnoreCase(value)) {
                    return "manual";
                }
                return "auto";
            }

        }

        /** Scene-referred look transform and baked SDR/HDR ACES display transforms. */
        public static final class Tonemap {
            public static final FloatSetting GAMMA =
                    clampedFloat("caustica.rt.tonemap.gamma", "tonemap.gamma", 1.0f, 0.1f, 5.0f);

            private Tonemap() {
            }
        }

        /**
         * Photographic grade applied before the look transform. Contrast, saturation and vignette default
         * to the look package's authored values so the package and the TOML file agree until edited here.
         */
        public static final class Grade {
            public static final BooleanSetting ENABLED =
                    bool("caustica.rt.grade.enabled", "grade.enabled", true);
            public static final FloatSetting CONTRAST =
                    clampedFloat("caustica.rt.grade.contrast", "grade.contrast",
                            dev.comfyfluffy.caustica.rt.RtLookPackage.current().grade().contrast(),
                            0.2f, 2.0f);
            public static final FloatSetting SATURATION =
                    clampedFloat("caustica.rt.grade.saturation", "grade.saturation",
                            dev.comfyfluffy.caustica.rt.RtLookPackage.current().grade().saturation(),
                            0.0f, 2.0f);
            public static final FloatSetting VIGNETTE =
                    clampedFloat("caustica.rt.grade.vignette", "grade.vignette",
                            dev.comfyfluffy.caustica.rt.RtLookPackage.current().grade().vignette(),
                            0.0f, 1.0f);

            private Grade() {
            }
        }

        /** Analytic height fog and light shafts along the primary camera ray. */
        public static final class Atmosphere {
            public static final BooleanSetting ENABLED =
                    bool("caustica.rt.atmosphere.enabled", "atmosphere.enabled", true);
            public static final FloatSetting DENSITY =
                    clampedFloat("caustica.rt.atmosphere.density", "atmosphere.density",
                            dev.comfyfluffy.caustica.rt.RtLookPackage.current().atmosphere().density(),
                            0.0f, 0.05f);
            public static final FloatSetting SCALE_HEIGHT =
                    clampedFloat("caustica.rt.atmosphere.scaleHeight", "atmosphere.scale-height",
                            dev.comfyfluffy.caustica.rt.RtLookPackage.current().atmosphere().scaleHeight(),
                            1.0f, 512.0f);
            public static final FloatSetting ANISOTROPY =
                    clampedFloat("caustica.rt.atmosphere.anisotropy", "atmosphere.anisotropy",
                            dev.comfyfluffy.caustica.rt.RtLookPackage.current().atmosphere().anisotropy(),
                            -0.95f, 0.95f);
            public static final FloatSetting SUN_SCATTER =
                    clampedFloat("caustica.rt.atmosphere.sunScatter", "atmosphere.sun-scatter",
                            dev.comfyfluffy.caustica.rt.RtLookPackage.current().atmosphere().sunScatter(),
                            0.0f, 4.0f);
            public static final FloatSetting SKY_SCATTER =
                    clampedFloat("caustica.rt.atmosphere.skyScatter", "atmosphere.sky-scatter",
                            dev.comfyfluffy.caustica.rt.RtLookPackage.current().atmosphere().skyScatter(),
                            0.0f, 4.0f);
            public static final FloatSetting SHAFTS =
                    clampedFloat("caustica.rt.atmosphere.shafts", "atmosphere.shafts",
                            dev.comfyfluffy.caustica.rt.RtLookPackage.current().atmosphere().shaftVisibility(),
                            0.0f, 1.0f);
            public static final FloatSetting LOCAL_LIGHT =
                    clampedFloat("caustica.rt.atmosphere.localLight", "atmosphere.local-light", 1.0f, 0.0f, 4.0f);

            private Atmosphere() {
            }
        }

        /** Leaf and plant wind sway (shader-space foliage deformation, see wind.slang). */
        public static final class Wind {
            public static final BooleanSetting ENABLED =
                    bool("caustica.rt.wind.enabled", "wind.enabled", true);
            public static final FloatSetting STRENGTH =
                    clampedFloat("caustica.rt.wind.strength", "wind.strength", 1.0f, 0.0f, 3.0f);
            public static final FloatSetting SPEED =
                    clampedFloat("caustica.rt.wind.speed", "wind.speed", 1.0f, 0.0f, 3.0f);

            private Wind() {
            }
        }

        /** Rain/snow coupling: wet and snowy surfaces, puddles, overcast fog/clouds and storm wind. */
        public static final class Weather {
            public static final BooleanSetting ENABLED =
                    bool("caustica.rt.weather.enabled", "weather.enabled", true);
            public static final FloatSetting WETNESS =
                    clampedFloat("caustica.rt.weather.wetness", "weather.wetness", 1.0f, 0.0f, 2.0f);
            public static final FloatSetting PUDDLES =
                    clampedFloat("caustica.rt.weather.puddles", "weather.puddles", 0.8f, 0.0f, 1.0f);
            public static final FloatSetting FOG =
                    clampedFloat("caustica.rt.weather.fog", "weather.fog", 1.0f, 0.0f, 2.0f);
            public static final FloatSetting CLOUDS =
                    clampedFloat("caustica.rt.weather.clouds", "weather.clouds", 1.0f, 0.0f, 2.0f);

            private Weather() {
            }
        }

        /**
         * LSS effects (VK_NV_ray_tracing_linear_swept_spheres): hardware-intersected rain capsules and
         * snow spheres, the ray-traced fishing line, and emissive lightning chains. Devices without
         * the extension render the vanilla-style billboard/fallback paths regardless of these
         * settings; everything here is read per frame and safe to change live.
         */
        public static final class Lss {
            /** Master switch for every LSS effect (the fishing line follows this too). */
            public static final BooleanSetting ENABLED =
                    bool("caustica.rt.lss.enabled", "lss.enabled", true);
            /** Ray-traced rain/snow replacing the vanilla billboard drops. */
            public static final BooleanSetting PRECIPITATION =
                    bool("caustica.rt.lss.precipitation", "lss.precipitation", true);
            public static final FloatSetting PRECIPITATION_AMOUNT =
                    clampedFloat("caustica.rt.lss.precipitationAmount", "lss.precipitation-amount", 1.0f, 0.0f, 2.0f);
            public static final FloatSetting PRECIPITATION_RANGE =
                    clampedFloat("caustica.rt.lss.precipitationRange", "lss.precipitation-range", 24.0f, 8.0f, 48.0f);
            /** Emissive lightning chains visible (and lighting the scene) in the ray-traced world. */
            public static final BooleanSetting LIGHTNING =
                    bool("caustica.rt.lss.lightning", "lss.lightning", true);

            private Lss() {
            }
        }

        /** NUMOS sky + volumetric cloud renderer bridge (stage 1: sky misses and screen clouds). */
        public static final class Numos {
            public static final BooleanSetting ENABLED = bool("caustica.rt.numos.enabled", "numos.enabled", true);
            public static final BooleanSetting SKY = bool("caustica.rt.numos.sky", "numos.sky", true);
            public static final BooleanSetting CLOUDS = bool("caustica.rt.numos.clouds", "numos.clouds", true);
            public static final FloatSetting BRIGHTNESS =
                    clampedFloat("caustica.rt.numos.brightness", "numos.brightness", 1.0f, 0.02f, 8.0f);
            public static final FloatSetting CLOUD_COVERAGE =
                    clampedFloat("caustica.rt.numos.cloudCoverage", "numos.cloud-coverage", 0.54f, 0.0f, 1.0f);
            public static final FloatSetting CLOUD_DENSITY =
                    clampedFloat("caustica.rt.numos.cloudDensity", "numos.cloud-density", 20.0f, 0.0f, 80.0f);
            public static final FloatSetting CLOUD_ALTITUDE =
                    clampedFloat("caustica.rt.numos.cloudAltitude", "numos.cloud-altitude", 1.3f, 0.3f, 8.0f);
            public static final FloatSetting CLOUD_SHADOW =
                    clampedFloat("caustica.rt.numos.cloudShadow", "numos.cloud-shadow", 0.3f, 0.0f, 1.0f);

            private Numos() {
            }
        }

        /** Render-frame timing + hitch logging. See {@code RtFrameStats}. */
        public static final class FrameStats {
            public static final BooleanSetting ENABLED = bool("caustica.rt.frameStats", "frame-stats.enabled", false);

            private FrameStats() {
            }
        }

        /** Optional high-dynamic-range screenshot output paired with vanilla's F2 PNG. */
        public static final class Screenshots {
            public static final BooleanSetting EXR_ENABLED =
                    bool("caustica.rt.screenshots.exr", "screenshots.exr-enabled", false);

            private Screenshots() {
            }
        }

        /** Startup Vulkan inventory + {@code VK_EXT_device_fault} reporting on device loss. See {@code VulkanDiagnostics}. */
        public static final class Diagnostics {
            /** Heavy driver-side crash diagnostics: vendor diagnostics-config extensions (shader debug
             * info, resource tracking, automatic checkpoints, shader error reporting) and the
             * {@code deviceFaultVendorBinary} feature (vendor-format crash dump on device loss). Off by
             * default: measured ~10x BLAS build time / -20% fps when enabled. Plain {@code deviceFault}
             * reporting (fault addresses + vendor records) is always on and unaffected. Turn on only
             * while chasing a live device-loss crash. */
            public static final BooleanSetting HEAVY_CRASH_DIAGNOSTICS =
                    bool("caustica.rt.heavyCrashDiagnostics", "diagnostics.heavy-crash-diagnostics", false);
            /**
             * Nsight Aftermath GPU crash dumps on device loss: writes {@code caustica-*.nv-gpudmp}
             * (openable in Nsight Graphics) and a decoded {@code .json} summary into the game directory.
             * Enabled by default; base collection is lightweight. Heavy details (resource tracking,
             * automatic checkpoints, shader debug info) still require {@link #HEAVY_CRASH_DIAGNOSTICS}.
             */
            public static final BooleanSetting GPU_CRASH_DUMPS =
                    bool("caustica.rt.gpuCrashDumps", "diagnostics.gpu-crash-dumps", true);
            /**
             * Self-test for the crash dump pipeline: deliberately hangs the GPU once (device lost) shortly
             * after the first world frames. Only honoured when {@link #GPU_CRASH_DUMPS} is enabled. Off by
             * default; takes effect on the next world join and crashes the GPU session.
             */
            public static final BooleanSetting TEST_GPU_CRASH =
                    bool("caustica.rt.testGpuCrash", "diagnostics.test-gpu-crash", false);

            private Diagnostics() {
            }
        }

        /**
         * HDR display output. When enabled the swapchain is created in PQ (ST.2084/HDR10 — the display-ready
         * encoding both HDR10 swapchains and DLSS Frame Generation require; whatever pixel format the surface
         * pairs with that color space, commonly a 10-bit UNORM), falling back to SDR if the surface doesn't
         * advertise it. The ACES LUT owns scene-to-display mapping; {@code uiNits} places SDR-authored UI
         * in that PQ output, while {@code peakNits} selects the LUT's mastering target.
         */
        public static final class Hdr {
            public static final BooleanSetting ENABLED = bool("caustica.rt.hdr", "hdr.enabled", false);
            public static final FloatSetting UI_NITS =
                    clampedFloat("caustica.rt.hdr.uiNits", "hdr.ui-nits", 200.0f, 80.0f, 500.0f);

            // ACES HDR LUTs are available only for these mastering targets.
            public static final List<Integer> PEAK_NITS_STEPS = List.of(500, 1000, 2000, 4000);
            public static final IntSetting PEAK_NITS =
                    intChoice("caustica.rt.hdr.peakNits", "hdr.peak-nits", 1000, PEAK_NITS_STEPS);

            // Surface capability and current swapchain state are separate: HDR controls remain available
            // while the swapchain is native SDR, so enabling HDR can recreate it in PQ.
            private static volatile boolean SWAPCHAIN_PQ_AVAILABLE = false;
            private static volatile boolean SWAPCHAIN_PQ_ACTIVE = false;

            private Hdr() {
            }

            public static void setSwapchainPqAvailable(boolean available) {
                SWAPCHAIN_PQ_AVAILABLE = available;
            }

            public static void setSwapchainPqActive(boolean active) {
                SWAPCHAIN_PQ_ACTIVE = active;
            }

            /**
             * Whether this session's surface can create a PQ swapchain, independent of which format the
             * current swapchain uses.
             */
            public static boolean swapchainPqAvailable() {
                return SWAPCHAIN_PQ_AVAILABLE;
            }

            /** Whether the currently configured swapchain is HDR10/PQ rather than native SDR. */
            public static boolean swapchainPqActive() {
                return SWAPCHAIN_PQ_ACTIVE;
            }

            /**
             * Whether the HDR display path (world HDR + PQ swapchain + UI overlay) should be active this
             * frame. The option invalidates the surface configuration after changing {@link #ENABLED};
             * the ordinary resize/configure path recreates the swapchain in SDR or PQ.
             */
            public static boolean enabled() {
                return SWAPCHAIN_PQ_ACTIVE && ENABLED.value();
            }

            /** Absolute brightness assigned to SDR-authored UI in the PQ output. */
            public static float uiNits() {
                return UI_NITS.value();
            }

        }
    }

    public static final class Ngx {
        public static final OptionalStringSetting PATH = optionalString("caustica.ngx.path", "ngx.path");

        private Ngx() {
        }
    }

    private static BooleanSetting bool(String key, String tomlPath, boolean fallback) {
        return new BooleanSetting(key, tomlPath, fallback);
    }

    private static StringSetting string(String key, String tomlPath, String fallback, UnaryOperator<String> sanitize) {
        return new StringSetting(key, tomlPath, fallback, sanitize);
    }

    private static OptionalStringSetting optionalString(String key, String tomlPath) {
        return new OptionalStringSetting(key, tomlPath);
    }

    private static IntSetting intValue(String key, String tomlPath, int fallback) {
        return new IntSetting(key, tomlPath, fallback, v -> v);
    }

    private static IntSetting intAtLeast(String key, String tomlPath, int fallback, int min) {
        return new IntSetting(key, tomlPath, fallback, v -> Math.max(min, v));
    }

    private static IntSetting intChoice(String key, String tomlPath, int fallback, List<Integer> choices) {
        return new IntSetting(key, tomlPath, fallback, v -> choices.contains(v) ? v : fallback);
    }

    private static IntSetting clampedInt(String key, String tomlPath, int fallback, int min, int max) {
        return new IntSetting(key, tomlPath, fallback, v -> Math.clamp(v, min, max));
    }

    private static FloatSetting finiteFloat(String key, String tomlPath, float fallback) {
        return new FloatSetting(key, tomlPath, fallback, v -> v, v -> v, v -> Double.isFinite(v) ? v : fallback);
    }

    private static FloatSetting exposureScale(String key, String tomlPath, float fallback) {
        return new FloatSetting(key, tomlPath, fallback, v -> v, v -> v, v -> Math.clamp(v, 1.0e-4, 1.0e4));
    }

    private static FloatSetting clampedFloat(String key, String tomlPath, float fallback, float min, float max) {
        return new FloatSetting(key, tomlPath, fallback, v -> v, v -> v, v -> Math.clamp(v, min, max));
    }

    private static FloatSetting radians(String key, String tomlPath, float fallbackDegrees) {
        return new FloatSetting(key, tomlPath, fallbackDegrees, Math::toRadians, Math::toDegrees, v -> Double.isFinite(v) ? v : 0.0);
    }

    private static int defaultWorkerThreads() {
        return Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 4);
    }
}
