package dev.comfyfluffy.caustica.rt;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;

/**
 * Client-side weather state shared by the RT world shaders and the sky/cloud/fog settings. The client
 * level supplies instantaneous precipitation and thunder; wetness and snow cover are smoothed here over
 * real time so surfaces soak and dry out gradually instead of snapping with the weather level.
 */
final class RtWeather {
    // Rain wetness (0..1): reaches full after a few seconds of rain and dries slowly once it stops.
    float wetness;
    // Snow accumulation (0..1): builds in snowy biomes and melts after snowfall ends.
    float snowCover;
    // Local precipitation intensity (0..1.25, rain/snow plus thunder): drives overcast dimming, fog and clouds.
    float precipitation;
    // Whether the local precipitation kind is snow (else rain): picked fresh each update from the
    // camera biome, consumed by the LSS precipitation spawner to choose flakes over drops.
    boolean snowing;
    // Smoothed storm wind strength (0..1.25): follows precipitation slowly so weather changes ramp the
    // foliage response instead of spiking it for a frame, and lingers after the rain stops.
    float stormWind;

    private Object levelIdentity;

    void update(ClientLevel level, BlockPos cameraPos, float dt) {
        if (level != levelIdentity) {
            levelIdentity = level;
            wetness = 0f;
            snowCover = 0f;
            precipitation = 0f;
            snowing = false;
            stormWind = 0f;
        }
        float step = Math.clamp(dt, 0f, 0.1f);
        float rain = 0f;
        float thunder = 0f;
        Biome.Precipitation kind = Biome.Precipitation.NONE;
        if (level.canHaveWeather()) {
            rain = Math.clamp(level.getRainLevel(1f), 0f, 1f);
            thunder = Math.clamp(level.getThunderLevel(1f), 0f, 1f);
            if (rain > 0.001f) {
                kind = level.getPrecipitationAt(cameraPos);
            }
        }
        boolean snow = kind == Biome.Precipitation.SNOW;
        boolean wet = kind == Biome.Precipitation.RAIN;
        float local = kind == Biome.Precipitation.NONE ? 0f : rain;
        precipitation = Math.clamp(local + 0.25f * thunder * (snow || wet ? 1f : 0f), 0f, 1.25f);
        snowing = snow;
        wetness = approach(wetness, wet ? rain : 0f, step, 0.16f, 0.045f);
        snowCover = approach(snowCover, snow ? rain : 0f, step, 0.09f, 0.04f);
        stormWind = approach(stormWind, precipitation, step, 0.10f, 0.032f);
    }

    /** Decay all weather surface state when no client level is rendering. */
    void reset() {
        levelIdentity = null;
        wetness = 0f;
        snowCover = 0f;
        precipitation = 0f;
        snowing = false;
        stormWind = 0f;
    }

    private static float approach(float current, float target, float dt, float riseRate, float fallRate) {
        float rate = target > current ? riseRate : fallRate;
        float delta = rate * dt;
        if (current < target) {
            return Math.min(target, current + delta);
        }
        return Math.max(target, current - delta);
    }
}
