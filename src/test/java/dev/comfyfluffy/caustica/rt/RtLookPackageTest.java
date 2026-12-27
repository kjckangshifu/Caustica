package dev.comfyfluffy.caustica.rt;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class RtLookPackageTest {
    private static final String VALID = """
            {"schemaVersion":5,"id":"test","packageVersion":1,
             "exposure":{"minEv":-15,"maxEv":-2,"curve":"-2:-3,2:-2,8:0,15:1"},
             "lmt":{"resource":"lmt.bin"},
             "bloom":{"strength":0.08,"thresholdSceneLinear":1,"softKneeFraction":0.5,"radius":1,
             "levels":6},
             "lighting":{"sunIlluminanceLux":128000,"moonIlluminanceLux":5,
             "blockEmissionLuminanceCdM2":2000,"nightAirglowLuminanceCdM2":0.002,
             "starLuminanceCdM2":10,"moonPhaseFixedFraction":0.1},
             "sky":{"sunNoonSouthTiltDegrees":30,"sunAngularRadiusDegrees":0.6,
             "moonAngularRadiusDegrees":1.5,"sunDiscHalfAngleDegrees":16.7,
             "moonDiscHalfAngleDegrees":11.31,"groundAlbedo":0.1,"horizonSoftenDegrees":15},
             "grade":{"contrast":1.05,"saturation":1.1,"shadowTint":[0.97,1.0,1.05],
             "highlightTint":[1.04,1.0,0.95],"vignette":0.2},
             "atmosphere":{"density":0.002,"scaleHeight":48,"albedo":[0.94,0.97,1.0],
             "anisotropy":0.78,"sunScatter":0.45,"skyScatter":0.65,"shaftVisibility":0.85}}
            """;

    @Test
    void acceptsACompleteCurrentSchemaPackage() {
        RtLookPackage look = parse(VALID);
        assertEquals(6, look.bloom().levels());
        assertEquals(30.0f, look.sky().sunNoonSouthTiltDegrees());
        assertEquals(0.1f, look.sky().groundAlbedo());
        assertEquals(1.05f, look.grade().contrast());
        assertEquals(1.04f, look.grade().highlightTint().r());
        assertEquals(0.65f, look.atmosphere().skyScatter());
    }

    @Test
    void rejectsUnknownSchema() {
        assertThrows(IllegalArgumentException.class, () -> parse(VALID.replace("\"schemaVersion\":5",
                "\"schemaVersion\":4")));
    }

    @Test
    void rejectsInvalidPhysicalRanges() {
        assertThrows(IllegalArgumentException.class, () -> parse(VALID.replace("\"minEv\":-15",
                "\"minEv\":2")));
        // A pyramid deeper than the bloom pipeline allocates would index past its descriptor sets.
        assertThrows(IllegalArgumentException.class, () -> parse(VALID.replace("\"levels\":6",
                "\"levels\":9")));
        assertThrows(IllegalArgumentException.class, () -> parse(VALID.replace("\"groundAlbedo\":0.1",
                "\"groundAlbedo\":1.5")));
        // A fade still running at the nadir leaves the lower hemisphere with no settled colour.
        assertThrows(IllegalArgumentException.class, () -> parse(
                VALID.replace("\"horizonSoftenDegrees\":15", "\"horizonSoftenDegrees\":120")));
        assertThrows(IllegalArgumentException.class, () -> parse(
                VALID.replace("\"anisotropy\":0.78", "\"anisotropy\":1.0")));
        assertThrows(IllegalArgumentException.class, () -> parse(
                VALID.replace("\"vignette\":0.2", "\"vignette\":1.2")));
        assertThrows(IllegalArgumentException.class, () -> parse(
                VALID.replace("\"albedo\":[0.94,0.97,1.0]", "\"albedo\":[0.94,0.97]")));
    }

    @Test
    void rejectsAMissingSkySection() {
        assertThrows(IllegalArgumentException.class, () -> parse(VALID.replace("\"sky\":", "\"nope\":")));
    }

    private static RtLookPackage parse(String json) {
        return RtLookPackage.parse(JsonParser.parseString(json).getAsJsonObject(),
                "/caustica/color/looks/test/look.json");
    }
}
