// Exponential height fog for the primary camera segment. Pure math: the raygen supplies the fog
// parameters from WorldPush and composes the in-scatter with the celestial light and sky dome it
// already has. The profile is density * exp(-max(y - referenceHeight, 0) / scaleHeight): constant
// at or below the reference (sea level) so flooded caves do not get denser than the surface, and
// thinning with altitude above it. The integral along an oblique ray is closed-form per segment.

// Optical depth from a ray starting at worldY moving rdY per block for segmentLength blocks.
public float heightFogOpticalDepth(float worldY, float rdY, float segmentLength,
                                   float density, float referenceHeight, float scaleHeight) {
    if (density <= 0.0 || segmentLength <= 0.0) {
        return 0.0;
    }
    float h = max(scaleHeight, 1.0e-3);
    float a = worldY - referenceHeight;
    float b = a + rdY * segmentLength;
    // Entirely at or below the reference: uniform sea-level density.
    if (a <= 0.0 && b <= 0.0) {
        return density * segmentLength;
    }
    // Nearly horizontal: density is constant across the segment to first order.
    if (abs(rdY) < 1.0e-4) {
        return density * exp(-max(a, 0.0) / h) * segmentLength;
    }
    // Crossing the reference plane from below: uniform below, exponential above.
    if (a < 0.0 && b > 0.0) {
        float belowLength = -a / rdY;
        float below = density * belowLength;
        float above = density * (h / rdY) * (1.0 - exp(-b / h));
        return below + above;
    }
    // Crossing the reference plane from above: exponential above, uniform below.
    if (a > 0.0 && b < 0.0) {
        float aboveLength = -a / rdY;
        float above = density * (h / rdY) * (exp(-a / h) - 1.0);
        float below = density * (segmentLength - aboveLength);
        return above + below;
    }
    // Both endpoints at or above the reference: closed-form exponential integral.
    return density * (h / rdY) * (exp(-max(a, 0.0) / h) - exp(-max(b, 0.0) / h));
}

// Local extinction coefficient at a world height, matching heightFogOpticalDepth's profile: constant
// at or below the reference height and thinning exponentially above it.
public float heightFogDensity(float worldY, float density, float referenceHeight, float scaleHeight) {
    if (density <= 0.0) {
        return 0.0;
    }
    return density * exp(-max(worldY - referenceHeight, 0.0) / max(scaleHeight, 1.0e-3));
}
