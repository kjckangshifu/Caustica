package dev.comfyfluffy.caustica.rt;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Immutable, versioned calibration package for the scene-to-display pipeline.
 *
 * <p>The default package is deliberately a classpath asset rather than mutable TOML configuration:
 * exposure shaping, its scene-referred LMT, and the photometric light anchors are one authored look
 * and must move together. A future package selector can load another directory with the same schema
 * without reintroducing independent knobs.
 */
public record RtLookPackage(
        int schemaVersion,
        String id,
        int packageVersion,
        Exposure exposure,
        String lmtResource,
        Bloom bloom,
        Lighting lighting,
        Sky sky,
        Grade grade,
        Atmosphere atmosphere) {
    public static final int SCHEMA_VERSION = 5;
    /** Mirrors RtBloomPipeline.MAX_LEVELS; validated here so a bad package fails at load, not at resize. */
    private static final int MAX_BLOOM_LEVELS = 8;
    public static final String DEFAULT_ID = "default";
    public static final String DEFAULT_JSON = "/caustica/color/looks/default/look.json";
    private static final RtLookPackage DEFAULT = load(DEFAULT_JSON);

    public static RtLookPackage current() {
        return DEFAULT;
    }

    static RtLookPackage parse(JsonObject root, String jsonResource) {
        int schemaVersion = requiredInt(root, "schemaVersion");
        if (schemaVersion != SCHEMA_VERSION) {
            throw new IllegalArgumentException(jsonResource + ": unsupported look-package schema "
                    + schemaVersion);
        }
        String id = requiredString(root, "id");
        if (id.isBlank()) {
            throw new IllegalArgumentException(jsonResource + ": id must not be blank");
        }
        int packageVersion = requiredInt(root, "packageVersion");
        if (packageVersion < 1) {
            throw new IllegalArgumentException(jsonResource + ": packageVersion must be at least 1");
        }

        JsonObject exposureJson = requiredObject(root, "exposure");
        Exposure exposure = new Exposure(
                requiredFinite(exposureJson, "minEv"),
                requiredFinite(exposureJson, "maxEv"),
                requiredString(exposureJson, "curve"));
        if (exposure.minEv() > exposure.maxEv()) {
            throw new IllegalArgumentException(jsonResource + ": exposure.minEv must be <= maxEv");
        }
        if (exposure.curve().isBlank()) {
            throw new IllegalArgumentException(jsonResource + ": exposure.curve must not be blank");
        }
        validateCurve(exposure.curve(), jsonResource);

        JsonObject lmt = requiredObject(root, "lmt");
        String lmtFile = requiredString(lmt, "resource");
        if (lmtFile.isBlank() || lmtFile.contains("/") || lmtFile.contains("\\")
                || ".".equals(lmtFile) || "..".equals(lmtFile)) {
            throw new IllegalArgumentException(jsonResource + ": lmt.resource must be a local file name");
        }
        int slash = jsonResource.lastIndexOf('/');
        if (slash < 0) {
            throw new IllegalArgumentException("look-package resource must be absolute: " + jsonResource);
        }
        String lmtResource = jsonResource.substring(0, slash + 1) + lmtFile;

        JsonObject bloomJson = requiredObject(root, "bloom");
        Bloom bloom = new Bloom(
                requiredFinite(bloomJson, "strength"),
                requiredFinite(bloomJson, "thresholdSceneLinear"),
                requiredFinite(bloomJson, "softKneeFraction"),
                requiredFinite(bloomJson, "radius"),
                requiredInt(bloomJson, "levels"));
        requireRange(bloom.strength(), 0.0f, 2.0f, jsonResource, "bloom.strength");
        requireRange(bloom.thresholdSceneLinear(), 0.0f, 65504.0f,
                jsonResource, "bloom.thresholdSceneLinear");
        requireRange(bloom.softKneeFraction(), 0.0f, 1.0f,
                jsonResource, "bloom.softKneeFraction");
        requireRange(bloom.radius(), 0.25f, 4.0f, jsonResource, "bloom.radius");
        if (bloom.levels() < 1 || bloom.levels() > MAX_BLOOM_LEVELS) {
            throw new IllegalArgumentException(jsonResource + ": bloom.levels must be in [1,"
                    + MAX_BLOOM_LEVELS + "]");
        }

        JsonObject lightingJson = requiredObject(root, "lighting");
        Lighting lighting = new Lighting(
                positive(lightingJson, "sunIlluminanceLux", jsonResource),
                positive(lightingJson, "moonIlluminanceLux", jsonResource),
                positive(lightingJson, "blockEmissionLuminanceCdM2", jsonResource),
                nonNegative(lightingJson, "nightAirglowLuminanceCdM2", jsonResource),
                nonNegative(lightingJson, "starLuminanceCdM2", jsonResource),
                nonNegative(lightingJson, "moonPhaseFixedFraction", jsonResource));
        if (lighting.moonPhaseFixedFraction() > 1.0f) {
            throw new IllegalArgumentException(jsonResource
                    + ": lighting.moonPhaseFixedFraction must be in [0,1]");
        }

        JsonObject skyJson = requiredObject(root, "sky");
        Sky sky = new Sky(
                requiredFinite(skyJson, "sunNoonSouthTiltDegrees"),
                nonNegative(skyJson, "sunAngularRadiusDegrees", jsonResource, "sky"),
                nonNegative(skyJson, "moonAngularRadiusDegrees", jsonResource, "sky"),
                positive(skyJson, "sunDiscHalfAngleDegrees", jsonResource, "sky"),
                positive(skyJson, "moonDiscHalfAngleDegrees", jsonResource, "sky"),
                nonNegative(skyJson, "groundAlbedo", jsonResource, "sky"),
                nonNegative(skyJson, "horizonSoftenDegrees", jsonResource, "sky"));
        requireRange(sky.sunNoonSouthTiltDegrees(), -89.0f, 89.0f,
                jsonResource, "sky.sunNoonSouthTiltDegrees");
        // The NEE radius only jitters the shadow ray, so it sets penumbra softness; the disc half-angle is
        // how large the body is DRAWN, matching vanilla's quads (which are ~60x the real sun). Both are
        // angles on the sky, so both stay well inside a quarter turn.
        requireRange(sky.sunAngularRadiusDegrees(), 0.0f, 20.0f,
                jsonResource, "sky.sunAngularRadiusDegrees");
        requireRange(sky.moonAngularRadiusDegrees(), 0.0f, 20.0f,
                jsonResource, "sky.moonAngularRadiusDegrees");
        requireRange(sky.sunDiscHalfAngleDegrees(), 0.0f, 45.0f,
                jsonResource, "sky.sunDiscHalfAngleDegrees");
        requireRange(sky.moonDiscHalfAngleDegrees(), 0.0f, 45.0f,
                jsonResource, "sky.moonDiscHalfAngleDegrees");
        requireRange(sky.groundAlbedo(), 0.0f, 1.0f, jsonResource, "sky.groundAlbedo");
        // Beyond a quarter turn the fade would still be running at the nadir, leaving the lower hemisphere
        // with no settled colour at all.
        requireRange(sky.horizonSoftenDegrees(), 0.0f, 90.0f,
                jsonResource, "sky.horizonSoftenDegrees");

        JsonObject gradeJson = requiredObject(root, "grade");
        Color3 shadowTint = color3(gradeJson, "shadowTint", jsonResource, "grade");
        Color3 highlightTint = color3(gradeJson, "highlightTint", jsonResource, "grade");
        Grade grade = new Grade(
                requiredFinite(gradeJson, "contrast"),
                requiredFinite(gradeJson, "saturation"),
                shadowTint,
                highlightTint,
                requiredFinite(gradeJson, "vignette"));
        requireRange(grade.contrast(), 0.2f, 2.0f, jsonResource, "grade.contrast");
        requireRange(grade.saturation(), 0.0f, 2.0f, jsonResource, "grade.saturation");
        requireRange(grade.vignette(), 0.0f, 1.0f, jsonResource, "grade.vignette");

        JsonObject atmosphereJson = requiredObject(root, "atmosphere");
        Atmosphere atmosphere = new Atmosphere(
                nonNegative(atmosphereJson, "density", jsonResource, "atmosphere"),
                positive(atmosphereJson, "scaleHeight", jsonResource, "atmosphere"),
                color3(atmosphereJson, "albedo", jsonResource, "atmosphere"),
                requiredFinite(atmosphereJson, "anisotropy"),
                nonNegative(atmosphereJson, "sunScatter", jsonResource, "atmosphere"),
                nonNegative(atmosphereJson, "skyScatter", jsonResource, "atmosphere"),
                nonNegative(atmosphereJson, "shaftVisibility", jsonResource, "atmosphere"));
        requireRange(atmosphere.density(), 0.0f, 0.05f, jsonResource, "atmosphere.density");
        requireRange(atmosphere.scaleHeight(), 1.0f, 512.0f, jsonResource, "atmosphere.scaleHeight");
        requireRange(atmosphere.anisotropy(), -0.95f, 0.95f, jsonResource, "atmosphere.anisotropy");
        requireRange(atmosphere.sunScatter(), 0.0f, 4.0f, jsonResource, "atmosphere.sunScatter");
        requireRange(atmosphere.skyScatter(), 0.0f, 4.0f, jsonResource, "atmosphere.skyScatter");
        requireRange(atmosphere.shaftVisibility(), 0.0f, 1.0f, jsonResource,
                "atmosphere.shaftVisibility");

        return new RtLookPackage(schemaVersion, id, packageVersion, exposure, lmtResource, bloom,
                lighting, sky, grade, atmosphere);
    }

    private static RtLookPackage load(String resource) {
        try (InputStream stream = RtLookPackage.class.getResourceAsStream(resource)) {
            if (stream == null) {
                throw new IllegalStateException("missing look package " + resource);
            }
            try (InputStreamReader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                RtLookPackage value = parse(JsonParser.parseReader(reader).getAsJsonObject(), resource);
                if (RtLookPackage.class.getResource(value.lmtResource()) == null) {
                    throw new IllegalStateException(resource + ": missing LMT " + value.lmtResource());
                }
                return value;
            }
        } catch (IOException | RuntimeException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static JsonObject requiredObject(JsonObject object, String name) {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonObject()) {
            throw new IllegalArgumentException("missing object " + name);
        }
        return value.getAsJsonObject();
    }

    private static String requiredString(JsonObject object, String name) {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("missing string " + name);
        }
        return value.getAsString();
    }

    private static int requiredInt(JsonObject object, String name) {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("missing integer " + name);
        }
        return value.getAsInt();
    }

    private static float requiredFinite(JsonObject object, String name) {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("missing number " + name);
        }
        float result = value.getAsFloat();
        if (!Float.isFinite(result)) {
            throw new IllegalArgumentException(name + " must be finite");
        }
        return result;
    }

    private static float positive(JsonObject object, String name, String resource) {
        return positive(object, name, resource, "lighting");
    }

    private static float positive(JsonObject object, String name, String resource, String section) {
        float value = requiredFinite(object, name);
        if (value <= 0.0f) {
            throw new IllegalArgumentException(resource + ": " + section + "." + name
                    + " must be positive");
        }
        return value;
    }

    private static float nonNegative(JsonObject object, String name, String resource) {
        return nonNegative(object, name, resource, "lighting");
    }

    private static float nonNegative(JsonObject object, String name, String resource, String section) {
        float value = requiredFinite(object, name);
        if (value < 0.0f) {
            throw new IllegalArgumentException(resource + ": " + section + "." + name
                    + " must be non-negative");
        }
        return value;
    }

    private static void requireRange(float value, float min, float max, String resource, String name) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(resource + ": " + name + " must be in ["
                    + min + "," + max + "]");
        }
    }

    /** A three-component colour authored as an RGB array in transport (ACEScg) or multiplicative space. */
    private static Color3 color3(JsonObject object, String name, String resource, String section) {
        JsonElement element = object.get(name);
        if (element == null || !element.isJsonArray()) {
            throw new IllegalArgumentException(resource + ": " + section + "." + name
                    + " must be an RGB array");
        }
        JsonArray array = element.getAsJsonArray();
        if (array.size() != 3) {
            throw new IllegalArgumentException(resource + ": " + section + "." + name
                    + " must contain exactly three numbers");
        }
        float[] values = new float[3];
        for (int i = 0; i < 3; i++) {
            JsonElement channel = array.get(i);
            if (channel == null || !channel.isJsonPrimitive() || !channel.getAsJsonPrimitive().isNumber()) {
                throw new IllegalArgumentException(resource + ": " + section + "." + name
                        + " contains a non-number");
            }
            float value = channel.getAsFloat();
            if (!Float.isFinite(value) || value < 0.0f || value > 2.0f) {
                throw new IllegalArgumentException(resource + ": " + section + "." + name
                        + " channels must be in [0,2]");
            }
            values[i] = value;
        }
        return new Color3(values[0], values[1], values[2]);
    }

    private static void validateCurve(String spec, String resource) {
        String[] points = spec.split(",");
        if (points.length != 4) {
            throw new IllegalArgumentException(resource
                    + ": exposure.curve must contain exactly four sceneEv:compensationEv points");
        }
        float previousSceneEv = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < points.length; i++) {
            String[] pair = points[i].trim().split(":", -1);
            if (pair.length != 2) {
                throw new IllegalArgumentException(resource + ": exposure.curve point " + (i + 1)
                        + " is not sceneEv:compensationEv");
            }
            float sceneEv;
            float compensationEv;
            try {
                sceneEv = Float.parseFloat(pair[0].trim());
                compensationEv = Float.parseFloat(pair[1].trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(resource + ": exposure.curve point " + (i + 1)
                        + " contains a non-number", e);
            }
            if (!Float.isFinite(sceneEv) || !Float.isFinite(compensationEv)) {
                throw new IllegalArgumentException(resource + ": exposure.curve point " + (i + 1)
                        + " must be finite");
            }
            if (sceneEv - previousSceneEv < 1.0e-4f) {
                throw new IllegalArgumentException(resource
                        + ": exposure.curve scene EV points must be strictly increasing");
            }
            previousSceneEv = sceneEv;
        }
    }

    public record Exposure(float minEv, float maxEv, String curve) {
    }

    /**
     * Bloom pyramid (see {@code RtBloomPipeline}). {@code radius} is the upsample tent radius in SOURCE
     * texels, so it needs no resolution scaling; {@code levels} is how many octaves of skirt the effect
     * reaches over, which is what sets its width.
     */
    public record Bloom(float strength, float thresholdSceneLinear, float softKneeFraction, float radius,
                        int levels) {
    }

    /**
     * Photometric anchors. {@code nightAirglowLuminanceCdM2} is airglow plus unresolved starlight—the
     * physical floor of a moonless night, approximately 1e-3 cd/m². Atmospheric multiple scattering is
     * evaluated separately.
     */
    public record Lighting(
            float sunIlluminanceLux,
            float moonIlluminanceLux,
            float blockEmissionLuminanceCdM2,
            float nightAirglowLuminanceCdM2,
            float starLuminanceCdM2,
            float moonPhaseFixedFraction) {
        public float moonPhaseFraction() {
            return 1.0f - moonPhaseFixedFraction;
        }
    }

    /**
     * Sky geometry. These were {@code caustica.rt.*} system properties, which left the shape of the sky
     * outside the versioned package that owns every other photometric decision; they belong with the
     * exposure curve, the LMT and the light anchors already authored here.
     */
    public record Sky(
            float sunNoonSouthTiltDegrees,
            /** Half-angle the NEE shadow ray samples about the body: sets penumbra softness only. */
            float sunAngularRadiusDegrees,
            float moonAngularRadiusDegrees,
            /** Half-angle the body is DRAWN at, matching vanilla's quads: atan(0.30) and atan(0.20). */
            float sunDiscHalfAngleDegrees,
            float moonDiscHalfAngleDegrees,
            float groundAlbedo,
            /**
             * Dip over which the atmosphere's ground fades in below the horizon. The surface is a real
             * discontinuity in the model — ~20 EV per degree of elevation at sea level under a high sun,
             * and up to ~50 at a low one — and Minecraft never shows the terrain that would justify it, so
             * without this the horizon reads as a hard grey line. Zero restores the hard ground.
             */
            float horizonSoftenDegrees) {
    }

    /** Linear three-channel colour in the authored look space. */
    public record Color3(float r, float g, float b) {
    }

    /**
     * Photographic grade applied to the exposed scene-linear image before the scene-referred look.
     * {@code contrast} is a power curve around 18% grey, {@code saturation} is a luma-preserving scale,
     * the tints multiply shadows and highlights respectively (1,1,1 is neutral), and {@code vignette} is
     * the lens falloff applied over the full frame.
     */
    public record Grade(
            float contrast,
            float saturation,
            Color3 shadowTint,
            Color3 highlightTint,
            float vignette) {
    }

    /**
     * Analytic exponential height fog evaluated along the primary camera ray. {@code density} is the
     * extinction per block at sea level, {@code scaleHeight} the e-folding height in blocks, and
     * {@code albedo} the single-scattering albedo tint. {@code sunScatter} scales the Henyey-Greenstein
     * single-scattered direct light, {@code skyScatter} scales the ambient sky-radiance term, and
     * {@code shaftVisibility} is how strongly a shadow sample along the ray occludes the direct term
     * (light shafts). Zero density disables the effect.
     */
    public record Atmosphere(
            float density,
            float scaleHeight,
            Color3 albedo,
            float anisotropy,
            float sunScatter,
            float skyScatter,
            float shaftVisibility) {
    }
}
