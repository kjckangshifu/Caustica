package dev.comfyfluffy.caustica.client;

import com.mojang.serialization.Codec;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaConfig.BooleanSetting;
import dev.comfyfluffy.caustica.CausticaConfig.FloatSetting;
import dev.comfyfluffy.caustica.CausticaConfig.IntSetting;
import dev.comfyfluffy.caustica.CausticaConfig.StringSetting;
import dev.comfyfluffy.caustica.mixin.OptionsSubScreenAccessor;
import dev.comfyfluffy.caustica.rt.RtDeviceBringup;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssFg;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.OptionsList;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;

/**
 * Builds the {@link OptionInstance} widgets shown in the RT section of the vanilla Video Settings screen
 * (injected by {@code VideoSettingsScreenMixin}). Each option is bound straight to a {@link CausticaConfig}
 * runtime setting: the initial value is read from the current config, and the value-update listener writes
 * back through {@code set(...)} so changes take effect on the next frame.
 *
 * <p>Only settings the renderer re-reads per-frame are exposed here — toggles that would require a device or
 * buffer-pool rebuild (worker threads, OMM, max-entity capacities, PBR material flags) are intentionally
 * left to the {@code -Dcaustica.*} startup surface. DLSS quality and presets are the exception: the
 * render resolution is queried from NGX for the chosen quality mode on every resize (see
 * {@code RtDlssRr.queryOptimalRenderSize}), and the RR and SR features are recreated live whenever
 * their {@code quality} or {@code preset} changes (see {@code RtDlssRr.ensureFeature} and
 * {@code RtDlssSr.ensureFeature}), so both are safe to expose here.
 */
public final class RtVideoOptions {
    static OptionInstance<Integer> frameGenerationMultiOption;
    static OptionInstance<Integer> frameGenerationTargetOption;

    private RtVideoOptions() {
    }

    /** Image tab: exposure, gamma and the photographic grade layer. */
    public static void addImageOptions(OptionsList list) {
        list.addSmall(exposureMode(), manualEv());
        list.addSmall(gamma(), grade());
        list.addSmall(gradeContrast(), gradeSaturation());
        list.addSmall(gradeVignette());
    }

    /** Atmosphere tab: sky and clouds, analytic height fog with light shafts, and foliage wind. */
    public static void addAtmosphereOptions(OptionsList list) {
        list.addBig(numosEnabled());
        list.addSmall(numosSky(), numosClouds());
        list.addSmall(numosBrightness(), numosCloudCoverage());
        list.addSmall(numosCloudDensity(), numosCloudAltitude());
        list.addSmall(numosCloudShadow());
        list.addBig(atmosphere());
        list.addSmall(fogDensity(), fogScaleHeight());
        list.addSmall(fogAnisotropy(), fogShafts());
        list.addSmall(fogSunScatter(), fogSkyScatter());
        list.addSmall(fogLocalLight());
        list.addBig(windEnabled());
        list.addSmall(windStrength(), windSpeed());
        list.addBig(weatherEnabled());
        list.addSmall(weatherWetness(), weatherPuddles());
        list.addSmall(weatherFog(), weatherClouds());
        list.addBig(lssEnabled());
        list.addSmall(lssRainSnow(), lssLightning());
        list.addSmall(lssPrecipitationAmount(), lssPrecipitationRange());
    }

    /** Quality tab: path-tracing budget, denoiser and DLSS controls. */
    public static void addQualityOptions(OptionsList list) {
        list.addSmall(spp(), maxBounces());
        list.addSmall(entities(), particles());
        list.addSmall(waterWaves(), denoiser());
        list.addSmall(dlssQuality(), dlssPreset());
        list.addSmall(dlssSrPreset());
    }

    /** Performance tab: frame generation and Reflex, shown only when the NGX query says they exist. */
    public static void addPerformanceOptions(OptionsList list) {
        frameGenerationMultiOption = null;
        frameGenerationTargetOption = null;
        try {
            RtDlssFg.INSTANCE.probeAvailabilityOnce();
        } catch (Throwable ignored) {
            // Keep the screen usable if the optional NGX capability query cannot run yet.
        }
        if (RtDlssFg.INSTANCE.isAvailable() && RtDlssFg.INSTANCE.multiFrameCountMax() > 0) {
            list.addBig(frameGeneration());
            if (RtDlssFg.INSTANCE.multiFrameCountMax() > 1) {
                frameGenerationMultiOption = frameGenerationMulti(RtDlssFg.INSTANCE.multiFrameCountMax());
                frameGenerationTargetOption = frameGenerationTarget();
                list.addSmall(frameGenerationMultiOption, frameGenerationTargetOption);
            }
        }
        if (RtDeviceBringup.reflexEnabled()) {
            list.addBig(reflex());
            list.addSmall(reflexBoost(), reflexFrameLimit());
        }
        refreshFrameGenerationControls(list);
    }

    /** Display tab: HDR output (when PQ-capable) and the debug view. */
    public static void addDisplayOptions(OptionsList list) {
        if (CausticaConfig.Rt.Hdr.swapchainPqAvailable()) {
            list.addBig(hdrEnabled());
            list.addSmall(hdrUiBrightness(), hdrPeak());
        }
        list.addBig(debugView());
    }

    /** Grey out the multiplier controls while Frame Generation is off, including after a live toggle. */
    public static void refreshFrameGenerationControls() {
        Minecraft minecraft = Minecraft.getInstance();
        OptionsList list = null;
        if (minecraft.gui.screen() instanceof VideoSettingsScreen screen) {
            list = ((OptionsSubScreenAccessor) screen).getList();
        } else if (minecraft.gui.screen() instanceof CausticaOptionsScreen screen) {
            list = screen.optionList();
        }
        if (list != null) {
            refreshFrameGenerationControls(list);
        }
    }

    public static void refreshFrameGenerationControls(OptionsList list) {
        boolean enabled = CausticaConfig.Rt.Fg.ENABLED.value();
        if (frameGenerationMultiOption != null) {
            AbstractWidget widget = list.findOption(frameGenerationMultiOption);
            if (widget != null) {
                widget.active = enabled;
            }
        }
        if (frameGenerationTargetOption != null) {
            AbstractWidget widget = list.findOption(frameGenerationTargetOption);
            if (widget != null) {
                // The target only applies to Dynamic MFG; grey it out for fixed multipliers.
                widget.active = enabled && CausticaConfig.Rt.Fg.MULTI_FRAME_COUNT.value() == 0;
            }
        }
    }

    static OptionInstance<Boolean> frameGeneration() {
        BooleanSetting setting = CausticaConfig.Rt.Fg.ENABLED;
        return OptionInstance.createBoolean(
            "caustica.options.rt.frameGeneration",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.frameGeneration.tooltip")),
            setting.value(),
            enabled -> {
                setting.set(enabled);
                refreshFrameGenerationControls();
            });
    }

    static OptionInstance<Integer> frameGenerationMulti(int maxGeneratedFrames) {
        IntSetting setting = CausticaConfig.Rt.Fg.MULTI_FRAME_COUNT;
        int stored = setting.value();
        int initial = stored == 0 ? 0 : Math.clamp(stored, 1, maxGeneratedFrames);
        List<Integer> choices = new ArrayList<>(maxGeneratedFrames + 1);
        for (int generatedFrames = 0; generatedFrames <= maxGeneratedFrames; generatedFrames++) {
            choices.add(generatedFrames);
        }
        return new OptionInstance<>(
            "caustica.options.rt.frameGenerationMulti",
            OptionInstance.cachedConstantTooltip(
                Component.translatable("caustica.options.rt.frameGenerationMulti.tooltip", maxGeneratedFrames)),
            // Enum/CycleButton already renders the caption (DisplayState.NAME_AND_VALUE); return only the value.
            (caption, generatedFrames) -> generatedFrames == 0
                ? Component.translatable("caustica.options.rt.frameGenerationMulti.dynamic")
                : Component.literal((generatedFrames + 1) + "x"),
            new OptionInstance.Enum<>(choices, Codec.INT),
            initial,
            generatedFrames -> {
                int previous = setting.value();
                if (previous == generatedFrames) {
                    return;
                }
                if (generatedFrames == 0) {
                    RtDlssFg.INSTANCE.enterDynamicMode(Math.max(1, previous));
                }
                setting.set(generatedFrames);
                // Dynamic mode reserves the maximum supported count up front; fixed values still need
                // the swapchain resized to their image budget before the next frame uses it.
                Minecraft.getInstance().invalidateSurfaceConfiguration();
                refreshFrameGenerationControls();
            });
    }

    static OptionInstance<Integer> frameGenerationTarget() {
        IntSetting setting = CausticaConfig.Rt.Fg.DYNAMIC_TARGET_FPS;
        return new OptionInstance<>(
            "caustica.options.rt.frameGenerationTarget",
            OptionInstance.cachedConstantTooltip(
                Component.translatable("caustica.options.rt.frameGenerationTarget.tooltip")),
            (caption, fps) -> fps == 0
                ? Component.translatable("caustica.options.rt.frameGenerationTarget.auto")
                : Component.literal(fps + " FPS"),
            new OptionInstance.IntRange(0, 500),
            Math.clamp(setting.value(), 0, 500),
            setting::set);
    }

    static OptionInstance<Boolean> reflex() {
        return OptionInstance.createBoolean(
            "caustica.options.rt.reflex",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.reflex.tooltip")),
            CausticaConfig.Rt.Reflex.ENABLED.value(),
            CausticaConfig.Rt.Reflex.ENABLED::set);
    }

    static OptionInstance<Boolean> reflexBoost() {
        return OptionInstance.createBoolean(
            "caustica.options.rt.reflexBoost",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.reflexBoost.tooltip")),
            CausticaConfig.Rt.Reflex.LOW_LATENCY_BOOST.value(),
            CausticaConfig.Rt.Reflex.LOW_LATENCY_BOOST::set);
    }

    static OptionInstance<Integer> reflexFrameLimit() {
        IntSetting setting = CausticaConfig.Rt.Reflex.MINIMUM_INTERVAL_US;
        int initial = Math.clamp(Math.round(setting.value() / 100.0f), 0, 1000);
        return new OptionInstance<>(
            "caustica.options.rt.reflexFrameLimit",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.reflexFrameLimit.tooltip")),
            (caption, tenthsMillis) -> Options.genericValueLabel(caption, tenthsMillis == 0
                ? Component.translatable("caustica.options.rt.reflexFrameLimit.off")
                : Component.literal(String.format(Locale.ROOT, "%.1f ms", tenthsMillis / 10.0f))),
            new OptionInstance.IntRange(0, 1000),
            initial,
            tenthsMillis -> setting.set(tenthsMillis * 100));
    }

    static OptionInstance<String> exposureMode() {
        StringSetting setting = CausticaConfig.Rt.Exposure.MODE;
        return new OptionInstance<>(
            "caustica.options.rt.exposureMode",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.exposureMode.tooltip")),
            // CycleButton (used for Enum values) already prepends "caption: " itself (DisplayState.
            // NAME_AND_VALUE), so this must return only the value's text, not caption + value again.
            (caption, value) -> Component.translatable("caustica.options.rt.exposureMode." + value),
            new OptionInstance.Enum<>(List.of("auto", "manual"), Codec.STRING),
            setting.get(),
            setting::set);
    }

    static OptionInstance<Integer> manualEv() {
        FloatSetting setting = CausticaConfig.Rt.Exposure.MANUAL_EV;
        return new OptionInstance<>(
            "caustica.options.rt.manualEv",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.manualEv.tooltip")),
            (caption, tenths) -> {
                float ev = tenths / 10.0f;
                String sign = ev > 0.0f ? "+" : "";
                return Options.genericValueLabel(caption,
                        Component.literal(sign + String.format(Locale.ROOT, "%.1f EV", ev)));
            },
            new OptionInstance.IntRange(-150, 150),
            Math.clamp(Math.round(setting.value() * 10.0f), -150, 150),
            tenths -> setting.set(tenths / 10.0f));
    }

    static OptionInstance<Integer> gamma() {
        FloatSetting setting = CausticaConfig.Rt.Tonemap.GAMMA;
        return new OptionInstance<>(
            "caustica.options.rt.gamma",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.gamma.tooltip")),
            (caption, hundredths) -> Options.genericValueLabel(caption,
                    Component.literal(String.format(Locale.ROOT, "%.2f", hundredths / 100.0f))),
            new OptionInstance.IntRange(50, 150),
            Math.clamp(Math.round(setting.value() * 100.0f), 50, 150),
            hundredths -> setting.set(hundredths / 100.0f));
    }

    static OptionInstance<Integer> spp() {
        IntSetting setting = CausticaConfig.Rt.Composite.SPP;
        return new OptionInstance<>(
            "caustica.options.rt.spp",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.spp.tooltip")),
            (caption, value) -> Options.genericValueLabel(caption, value),
            new OptionInstance.IntRange(1, 8),
            Math.clamp(setting.value(), 1, 8),
            setting::set);
    }

    static OptionInstance<Integer> maxBounces() {
        IntSetting setting = CausticaConfig.Rt.Composite.MAX_BOUNCES;
        return new OptionInstance<>(
            "caustica.options.rt.maxBounces",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.maxBounces.tooltip")),
            (caption, value) -> Options.genericValueLabel(caption, value),
            new OptionInstance.IntRange(2, 8),
            Math.clamp(setting.value(), 2, 8),
            setting::set);
    }

    static OptionInstance<Boolean> entities() {
        return bool("caustica.options.rt.entities", CausticaConfig.Rt.Entities.ENABLED);
    }

    static OptionInstance<Boolean> particles() {
        return bool("caustica.options.rt.particles", CausticaConfig.Rt.Entities.PARTICLES_ENABLED);
    }

    static OptionInstance<Boolean> waterWaves() {
        return bool("caustica.options.rt.waterWaves", CausticaConfig.Rt.Composite.WATER_WAVES);
    }

    static OptionInstance<Integer> denoiser() {
        IntSetting setting = CausticaConfig.Rt.Denoiser.MODE;
        List<Integer> steps = CausticaConfig.Rt.Denoiser.MODE_STEPS;
        int initialMode = steps.contains(setting.value()) ? setting.value() : CausticaConfig.Rt.Denoiser.MODE_RR;
        int initialPosition = steps.indexOf(initialMode);
        return new OptionInstance<>(
            "caustica.options.rt.denoiser",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.denoiser.tooltip")),
            (caption, position) -> Options.genericValueLabel(caption,
                    Component.translatable("caustica.options.rt.denoiser." + steps.get(position))),
            new OptionInstance.IntRange(0, steps.size() - 1),
            initialPosition,
            position -> setting.set(steps.get(position)));
    }

    static OptionInstance<Integer> dlssQuality() {
        IntSetting setting = CausticaConfig.Rt.DlssRr.QUALITY;
        List<Integer> steps = CausticaConfig.Rt.DlssRr.QUALITY_STEPS;
        int initialQuality = steps.contains(setting.value()) ? setting.value() : 0;
        int initialPosition = steps.indexOf(initialQuality);
        return new OptionInstance<>(
            "caustica.options.rt.dlssQuality",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.dlssQuality.tooltip")),
            (caption, position) -> Options.genericValueLabel(caption,
                    Component.translatable("caustica.options.rt.dlssQuality." + steps.get(position))),
            new OptionInstance.IntRange(0, steps.size() - 1),
            initialPosition,
            position -> setting.set(steps.get(position)));
    }

    static OptionInstance<Integer> dlssPreset() {
        IntSetting setting = CausticaConfig.Rt.DlssRr.PRESET;
        List<Integer> steps = CausticaConfig.Rt.DlssRr.PRESET_STEPS;
        int initialPreset = steps.contains(setting.value()) ? setting.value() : 0;
        return new OptionInstance<>(
            "caustica.options.rt.dlssPreset",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.dlssPreset.tooltip")),
            // Enum/CycleButton already renders the caption (DisplayState.NAME_AND_VALUE); return only the value.
            (caption, preset) -> Component.translatable("caustica.options.rt.dlssPreset." + preset),
            new OptionInstance.Enum<>(steps, Codec.INT),
            initialPreset,
            setting::set);
    }

    static OptionInstance<Integer> dlssSrPreset() {
        IntSetting setting = CausticaConfig.Rt.DlssSr.PRESET;
        List<Integer> steps = CausticaConfig.Rt.DlssSr.PRESET_STEPS;
        int initialPreset = steps.contains(setting.value()) ? setting.value() : 0;
        return new OptionInstance<>(
            "caustica.options.rt.dlssSrPreset",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.dlssSrPreset.tooltip")),
            (caption, preset) -> Component.translatable("caustica.options.rt.dlssSrPreset." + preset),
            new OptionInstance.Enum<>(steps, Codec.INT),
            initialPreset,
            setting::set);
    }

    static OptionInstance<Boolean> hdrEnabled() {
        BooleanSetting setting = CausticaConfig.Rt.Hdr.ENABLED;
        return OptionInstance.createBoolean(
            "caustica.options.rt.hdr",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.hdr.tooltip")),
            setting.value(),
            enabled -> {
                if (setting.value() != enabled) {
                    setting.set(enabled);
                    // Reuse the framebuffer-resize path at the next safe frame boundary. GpuSurface
                    // refuses configure() while an image is acquired, so doing it directly here is unsafe.
                    Minecraft.getInstance().invalidateSurfaceConfiguration();
                }
            });
    }

    static OptionInstance<Integer> hdrUiBrightness() {
        FloatSetting setting = CausticaConfig.Rt.Hdr.UI_NITS;
        return new OptionInstance<>(
            "caustica.options.rt.hdrUiBrightness",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.hdrUiBrightness.tooltip")),
            (caption, nits) -> Options.genericValueLabel(caption, Component.literal(nits + " nits")),
            new OptionInstance.IntRange(80, 500),
            Math.clamp(Math.round(setting.value()), 80, 500),
            nits -> setting.set(nits.floatValue()));
    }

    // Each step selects a baked ACES HDR mastering target. Changes take effect on the next frame.
    static OptionInstance<Integer> hdrPeak() {
        IntSetting setting = CausticaConfig.Rt.Hdr.PEAK_NITS;
        List<Integer> steps = CausticaConfig.Rt.Hdr.PEAK_NITS_STEPS;
        int initialPeak = steps.contains(setting.value()) ? setting.value() : 1000;
        int initialPosition = steps.indexOf(initialPeak);
        return new OptionInstance<>(
            "caustica.options.rt.hdrPeak",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.hdrPeak.tooltip")),
            (caption, position) -> Options.genericValueLabel(caption, Component.literal(steps.get(position) + " nits")),
            new OptionInstance.IntRange(0, steps.size() - 1),
            Math.max(initialPosition, 0),
            position -> setting.set(steps.get(position)));
    }

    static OptionInstance<Integer> debugView() {
        IntSetting setting = CausticaConfig.Rt.Composite.DEBUG_VIEW;
        return new OptionInstance<>(
            "caustica.options.rt.debugView",
            OptionInstance.cachedConstantTooltip(Component.translatable("caustica.options.rt.debugView.tooltip")),
            // CycleButton (used for Enum values) already prepends "caption: " itself (DisplayState.
            // NAME_AND_VALUE), so this must return only the value's text, not caption + value again.
            (caption, value) -> Component.translatable("caustica.options.rt.debugView." + value),
            new OptionInstance.Enum<>(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), Codec.INT),
            Math.clamp(setting.value(), 0, 9),
            setting::set);
    }

    static OptionInstance<Boolean> grade() {
        return bool("caustica.options.rt.grade", CausticaConfig.Rt.Grade.ENABLED);
    }

    static OptionInstance<Integer> gradeContrast() {
        return scaledFloat("caustica.options.rt.gradeContrast", CausticaConfig.Rt.Grade.CONTRAST,
                20, 200, 100.0f, "%.2f");
    }

    static OptionInstance<Integer> gradeSaturation() {
        return scaledFloat("caustica.options.rt.gradeSaturation", CausticaConfig.Rt.Grade.SATURATION,
                0, 200, 100.0f, "%.2f");
    }

    static OptionInstance<Integer> gradeVignette() {
        return scaledFloat("caustica.options.rt.gradeVignette", CausticaConfig.Rt.Grade.VIGNETTE,
                0, 100, 100.0f, "%.2f");
    }

    static OptionInstance<Boolean> atmosphere() {
        return bool("caustica.options.rt.atmosphere", CausticaConfig.Rt.Atmosphere.ENABLED);
    }

    static OptionInstance<Integer> fogDensity() {
        return scaledFloat("caustica.options.rt.fogDensity", CausticaConfig.Rt.Atmosphere.DENSITY,
                0, 500, 10000.0f, "%.4f");
    }

    static OptionInstance<Integer> fogScaleHeight() {
        return scaledFloat("caustica.options.rt.fogScaleHeight", CausticaConfig.Rt.Atmosphere.SCALE_HEIGHT,
                1, 512, 1.0f, "%.0f");
    }

    static OptionInstance<Integer> fogAnisotropy() {
        return scaledFloat("caustica.options.rt.fogAnisotropy", CausticaConfig.Rt.Atmosphere.ANISOTROPY,
                -95, 95, 100.0f, "%.2f");
    }

    static OptionInstance<Integer> fogSunScatter() {
        return scaledFloat("caustica.options.rt.fogSunScatter", CausticaConfig.Rt.Atmosphere.SUN_SCATTER,
                0, 400, 100.0f, "%.2f");
    }

    static OptionInstance<Integer> fogSkyScatter() {
        return scaledFloat("caustica.options.rt.fogSkyScatter", CausticaConfig.Rt.Atmosphere.SKY_SCATTER,
                0, 400, 100.0f, "%.2f");
    }

    static OptionInstance<Integer> fogShafts() {
        return scaledFloat("caustica.options.rt.fogShafts", CausticaConfig.Rt.Atmosphere.SHAFTS,
                0, 100, 100.0f, "%.2f");
    }

    static OptionInstance<Integer> fogLocalLight() {
        return scaledFloat("caustica.options.rt.fogLocalLight", CausticaConfig.Rt.Atmosphere.LOCAL_LIGHT,
                0, 400, 100.0f, "%.2f");
    }

    static OptionInstance<Boolean> windEnabled() {
        return bool("caustica.options.rt.wind", CausticaConfig.Rt.Wind.ENABLED);
    }

    static OptionInstance<Integer> windStrength() {
        return scaledFloat("caustica.options.rt.windStrength", CausticaConfig.Rt.Wind.STRENGTH,
                0, 300, 100.0f, "%.2f");
    }

    static OptionInstance<Integer> windSpeed() {
        return scaledFloat("caustica.options.rt.windSpeed", CausticaConfig.Rt.Wind.SPEED,
                0, 300, 100.0f, "%.2f");
    }

    static OptionInstance<Boolean> weatherEnabled() {
        return bool("caustica.options.rt.weather", CausticaConfig.Rt.Weather.ENABLED);
    }

    static OptionInstance<Integer> weatherWetness() {
        return scaledFloat("caustica.options.rt.weatherWetness", CausticaConfig.Rt.Weather.WETNESS,
                0, 200, 100.0f, "%.2f");
    }

    static OptionInstance<Integer> weatherPuddles() {
        return scaledFloat("caustica.options.rt.weatherPuddles", CausticaConfig.Rt.Weather.PUDDLES,
                0, 100, 100.0f, "%.2f");
    }

    static OptionInstance<Integer> weatherFog() {
        return scaledFloat("caustica.options.rt.weatherFog", CausticaConfig.Rt.Weather.FOG,
                0, 200, 100.0f, "%.2f");
    }

    static OptionInstance<Integer> weatherClouds() {
        return scaledFloat("caustica.options.rt.weatherClouds", CausticaConfig.Rt.Weather.CLOUDS,
                0, 200, 100.0f, "%.2f");
    }

    static OptionInstance<Boolean> lssEnabled() {
        return bool("caustica.options.rt.lss", CausticaConfig.Rt.Lss.ENABLED);
    }

    static OptionInstance<Boolean> lssRainSnow() {
        return bool("caustica.options.rt.lssRainSnow", CausticaConfig.Rt.Lss.PRECIPITATION);
    }

    static OptionInstance<Boolean> lssLightning() {
        return bool("caustica.options.rt.lssLightning", CausticaConfig.Rt.Lss.LIGHTNING);
    }

    static OptionInstance<Integer> lssPrecipitationAmount() {
        return scaledFloat("caustica.options.rt.lssPrecipitationAmount", CausticaConfig.Rt.Lss.PRECIPITATION_AMOUNT,
                0, 200, 100.0f, "%.2f");
    }

    static OptionInstance<Integer> lssPrecipitationRange() {
        return scaledFloat("caustica.options.rt.lssPrecipitationRange", CausticaConfig.Rt.Lss.PRECIPITATION_RANGE,
                8, 48, 1.0f, "%.0f");
    }

    static OptionInstance<Boolean> numosEnabled() {
        return bool("caustica.options.rt.numos", CausticaConfig.Rt.Numos.ENABLED);
    }

    static OptionInstance<Boolean> numosSky() {
        return bool("caustica.options.rt.numosSky", CausticaConfig.Rt.Numos.SKY);
    }

    static OptionInstance<Boolean> numosClouds() {
        return bool("caustica.options.rt.numosClouds", CausticaConfig.Rt.Numos.CLOUDS);
    }

    static OptionInstance<Integer> numosBrightness() {
        return scaledFloat("caustica.options.rt.numosBrightness", CausticaConfig.Rt.Numos.BRIGHTNESS,
                2, 800, 100.0f, "%.2f");
    }

    static OptionInstance<Integer> numosCloudCoverage() {
        return scaledFloat("caustica.options.rt.numosCloudCoverage", CausticaConfig.Rt.Numos.CLOUD_COVERAGE,
                0, 100, 100.0f, "%.2f");
    }

    static OptionInstance<Integer> numosCloudDensity() {
        return scaledFloat("caustica.options.rt.numosCloudDensity", CausticaConfig.Rt.Numos.CLOUD_DENSITY,
                0, 80, 1.0f, "%.0f");
    }

    static OptionInstance<Integer> numosCloudAltitude() {
        return scaledFloat("caustica.options.rt.numosCloudAltitude", CausticaConfig.Rt.Numos.CLOUD_ALTITUDE,
                3, 80, 10.0f, "%.1f");
    }

    static OptionInstance<Integer> numosCloudShadow() {
        return scaledFloat("caustica.options.rt.numosCloudShadow", CausticaConfig.Rt.Numos.CLOUD_SHADOW,
                0, 100, 100.0f, "%.2f");
    }

    /** Slider over a whole-number multiple of a float setting. */
    static OptionInstance<Integer> scaledFloat(String captionKey, FloatSetting setting, int min, int max,
            float scale, String format) {
        int initial = Math.clamp(Math.round(setting.value() * scale), min, max);
        return new OptionInstance<>(
            captionKey,
            OptionInstance.cachedConstantTooltip(Component.translatable(captionKey + ".tooltip")),
            (caption, scaled) -> Options.genericValueLabel(caption,
                    Component.literal(String.format(Locale.ROOT, format, scaled / scale))),
            new OptionInstance.IntRange(min, max),
            initial,
            scaled -> setting.set(scaled / scale));
    }

    static OptionInstance<Boolean> bool(String captionKey, BooleanSetting setting) {
        return OptionInstance.createBoolean(
            captionKey,
            OptionInstance.cachedConstantTooltip(Component.translatable(captionKey + ".tooltip")),
            setting.value(),
            setting::set);
    }
}
