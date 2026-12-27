package dev.comfyfluffy.caustica.rt.terrain;

/**
 * CPU mirror of world wind.slang: evaluates the same world-anchored wind field to deform real wind-section
 * vertices each frame. Positions are section-local; the section's rebased translation and the water-domain
 * anchor reconstruct the same rebased world coordinates the shader samples, and the same radial fade keeps
 * updated sections continuous with the static distant ones.
 */
final class RtWind {
    // Must match wind.slang WIND_FADE_START / WIND_FADE_END / amplitudes / direction.
    static final float FADE_START = 32f;
    static final float FADE_END = 48f;
    static final float PLANT_AMPLITUDE = 0.08f;
    static final float LEAF_AMPLITUDE = 0.025f;
    private static final float DIR_X;
    private static final float DIR_Z;
    private static final float PERP_X;
    private static final float PERP_Z;

    static {
        float len = (float) Math.sqrt(0.82f * 0.82f + 0.57f * 0.57f);
        DIR_X = 0.82f / len;
        DIR_Z = 0.57f / len;
        PERP_X = -DIR_Z;
        PERP_Z = DIR_X;
    }

    private static final int WIND_LEAF = 4;
    private static final int WIND_HANGING = 8;

    private RtWind() {
    }

    /**
     * Deform one wind section's vertices into {@code out}. Returns true if any vertex ended up with a
     * non-zero displacement (so the caller can remember that a cleanup update is needed when the section
     * leaves the update radius or wind is disabled).
     */
    static boolean displace(float[] base, int[] flags, float[] slopes, float[] intercepts, int vertCount,
                            float transX, float transY, float transZ, float baseYWorld,
                            float anchorX, float anchorZ,
                            float camX, float camZ,
                            float time, float strength, float speed,
                            float[] out) {
        boolean displaced = false;
        float t = time * Math.max(speed, 0f);
        for (int i = 0; i < vertCount; i++) {
            float bx = base[3 * i];
            float by = base[3 * i + 1];
            float bz = base[3 * i + 2];
            int f = flags[i];
            if (f == 0 || strength <= 0f) {
                out[3 * i] = bx;
                out[3 * i + 1] = by;
                out[3 * i + 2] = bz;
                continue;
            }
            float wx = bx + transX;
            float wy = by + transY;
            float wz = bz + transZ;
            float dx = wx - camX;
            float dz = wz - camZ;
            float dist = (float) Math.sqrt(dx * dx + dz * dz);
            float fade = (FADE_END - dist) / (FADE_END - FADE_START);
            fade = fade <= 0f ? 0f : (fade >= 1f ? 1f : fade);
            if (fade <= 0f) {
                out[3 * i] = bx;
                out[3 * i + 1] = by;
                out[3 * i + 2] = bz;
                continue;
            }
            boolean leaf = (f & WIND_LEAF) != 0;
            float slope = slopes[i];
            float localH;
            if (slope != 0f) {
                // Root-height span across the whole plant chain: zero at the rooted end, one at the tip.
                localH = slope * (wy + baseYWorld) + intercepts[i];
            } else {
                localH = wy - (float) Math.floor(wy);
                if ((f & WIND_HANGING) != 0) {
                    localH = 1f - localH;
                }
            }
            localH = Math.max(0f, Math.min(1f, localH));
            float xzX = wx + anchorX;
            float xzZ = wz + anchorZ;
            float along = xzX * DIR_X + xzZ * DIR_Z;
            float across = xzX * PERP_X + xzZ * PERP_Z;
            // Plants ride one slow coherent wave with a low spatial frequency (well under one radian per
            // block): every vertex of a blade — and of the crossed quad pair — sees nearly the same gust,
            // so the two planes bend as one body instead of shearing through each other, and the motion
            // reads as a whole-plant lean at any wind strength (no per-vertex flutter to convulse).
            // Leaves keep a faster per-vertex rustle with a tamer vertical phase so a face shimmers
            // without shearing against itself.
            float swing;
            if (leaf) {
                float broad = (float) Math.sin(along * 0.38f + t * 1.15f);
                float crossWave = (float) Math.sin(across * 0.72f - t * 0.85f + 1.3f);
                float flutterPhase = t * 3.6f + across * 2.6f + wy * 2.7f;
                float flutter = (float) Math.sin(flutterPhase) * 0.45f
                        + (float) Math.sin(flutterPhase * 1.73f + 1.1f) * 0.20f;
                swing = 0.55f * broad + 0.35f * crossWave + flutter;
            } else {
                float broad = (float) Math.sin(along * 0.15f + t * 1.15f);
                float crossWave = (float) Math.sin(across * 0.16f - t * 0.85f + 1.3f);
                swing = 0.62f * broad + 0.38f * crossWave;
            }
            // Cantilever-like weight: the root stays pinned, the tip moves most, and the mid-stem
            // participates (a pure quadratic concentrated the bend in the top block, so tall plants
            // read as a rigid stem with only the tip swaying).
            float weight = leaf ? 0.65f + 0.35f * localH : localH * (0.35f + 0.65f * localH);
            float amplitude = strength * weight * (leaf ? LEAF_AMPLITUDE : PLANT_AMPLITUDE) * fade;
            // Strictly one axis (wind direction plus a fixed cross component) with a height-weighted
            // magnitude: no vertical bob, so no pixel can ever move against the blade's lean.
            float dxx = (DIR_X * swing + PERP_X * swing * 0.35f) * amplitude;
            float dzz = (DIR_Z * swing + PERP_Z * swing * 0.35f) * amplitude;
            out[3 * i] = bx + dxx;
            out[3 * i + 1] = by;
            out[3 * i + 2] = bz + dzz;
            if (Math.abs(dxx) + Math.abs(dzz) > 1.0e-6f) {
                displaced = true;
            }
        }
        return displaced;
    }
}
