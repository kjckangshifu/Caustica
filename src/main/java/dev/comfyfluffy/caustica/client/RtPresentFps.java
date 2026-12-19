package dev.comfyfluffy.caustica.client;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.RtFramePresenter;
import dev.comfyfluffy.caustica.rt.RtReflex;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssFg;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssRr;

import java.util.Locale;

/** Appends Caustica's render/present comparison and active feature tags to the vanilla F3 FPS line. */
public final class RtPresentFps {
    private RtPresentFps() {
    }

    public static String augment(String vanillaFpsLine) {
        StringBuilder line = new StringBuilder(vanillaFpsLine);
        RtFramePresenter.PresentRate rate = RtFramePresenter.INSTANCE.presentRate();
        if (rate != null) {
            line.append(" | ").append(String.format(Locale.ROOT, "%.1f fps displayed (%.1f + %.1f)",
                    rate.presentedFps(), rate.renderedFps(), rate.generatedFps()));
        }
        if (RtFramePresenter.INSTANCE.isActive()) {
            line.append(" | MFG ");
            if (RtDlssFg.dynamicMode()) {
                line.append("Dynamic ");
            }
            line.append(RtDlssFg.INSTANCE.effectiveMultiFrameCount() + 1).append('x');
        }
        if (RtDlssRr.enabled() && RtDlssRr.INSTANCE.isReady()) {
            line.append(" | DLSS");
        }
        if (CausticaConfig.Rt.Hdr.enabled()) {
            line.append(" | HDR");
        }
        if (RtReflex.enabled() && RtReflex.INSTANCE.appliedSwapchain() != 0L) {
            line.append(" | Reflex");
        }
        return line.toString();
    }
}
