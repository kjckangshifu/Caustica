// Indirect pass of the wavefront renderer.
//
// Resumes the continuations the primary pass queued and runs the bounce loop: NEE toward the sun, RIS
// emitter lighting, thin-surface SSS, BSDF continuation and Russian roulette. It captures no guides and
// owns no motion vectors — guides and primary are deliberately absent from the include list
// below, so guide state cannot leak into this pass by accident.
//
// Lighting is iterative here rather than recursive from closest-hit, so maxRayRecursionDepth stays 1.
// At each surface vertex:
//   * NEE toward the sun — a single analytic directional light, gated by one hit-object visibility
//     query (TerminateOnFirstHit | SkipClosestHit). Lambertian BRDF = albedo/PI.
//   * a cosine-weighted Lambertian continuation ray (throughput *= albedo; the PI and cos cancel).
// Sky / ambient light needs no separate AO pass: continuation rays that escape land in world.rmiss,
// which returns sky radiance — so soft sky fill and contact AO both fall out of the path integral.
//
// Each frame emits a single SPP-averaged (still noisy) estimate; temporal convergence is the denoiser's
// job. With RR disabled the output is the raw noisy path trace — a reference view, not a converged
// image. Output is scene-linear ACEScg HDR (R16G16B16A16_SFLOAT); display mapping happens afterward.
//
// The build emits an ordinary TraceRay fallback and an optional EXT SER variant from this source.
import world_common;
import world_core;
import math;
import medium;
import segment;
import water;
import fog;
import trace;
#ifdef CAUSTICA_ENABLE_EXT_SER
import trace_ser;
#endif
import lighting;
import sky;
import bindings;

// Rain puddle pattern: a compact 2D value-noise pair (no texture fetch; world-pinned via the water anchor).
float weatherHash12(float2 p) {
    float3 p3 = frac(float3(p.x, p.y, p.x) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return frac((p3.x + p3.y) * p3.z);
}
float weatherNoise2(float2 p) {
    float2 i = floor(p);
    float2 f = frac(p);
    float2 u = f * f * (3.0 - 2.0 * f);
    return lerp(lerp(weatherHash12(i), weatherHash12(i + float2(1.0, 0.0)), u.x),
                lerp(weatherHash12(i + float2(0.0, 1.0)), weatherHash12(i + float2(1.0, 1.0)), u.x), u.y);
}

// Atmospheric transmittance LUT (RtSkyLut), also bound to world.rmiss at the same binding: raygen reads it
// to colour the NEE sun/moonlight, the miss shader reads it to tint the visible discs and stars.
// Raw NRD signal carried out of the path loop. Only the raw radiance and the raw first-bounce hit
// distance are produced here; RtNrd's prepare pass converts them into NRD's packed inputs (YCoCg
// radiance + normalized hit distance, oct-packed normal/roughness, UV motion vectors).
public struct NrdSignal {
    public float3 diffRadiance;
    public float3 specRadiance;
    public float diffHitSum;
    public float diffHitCount;
    public float specHitSum;
    public float specHitCount;
    // SIGMA shadow split: primary celestial NEE without visibility (pre-exposure), and the penumbra
    // radius in world units (0 = not extracted, NRD_HIT_MISS = lit / no occluder).
    public float3 shadowTermSum;
    public float penumbra;
};

// Missing continuation (escaped to sky) reported as NRD's FP16 "no occluder" distance.
static const float NRD_HIT_MISS = 65504.0;

// SIGMA shadow split applies only to a binary (fully visible or fully blocked) primary celestial shadow:
// tinted transmittance (stained glass, translucent panes, water caustics) stays in the radiance path
// because SIGMA_SHADOW carries a single-channel shadow.
bool nrdShadowExtractable(float3 vis) {
    float mx = max(vis.r, max(vis.g, vis.b));
    float mn = min(vis.r, min(vis.g, vis.b));
    return mx <= 1.0e-4 || mn >= 0.999;
}

// Penumbra radius for SIGMA: occluder distance * tan(light angular radius) / 2, or "lit" on a miss.
float nrdPenumbraRadius(float occluderT, float lightHalfAngle) {
    return occluderT < 0.0
            ? NRD_HIT_MISS
            : max(occluderT * tan(max(lightHalfAngle, 1.0e-5)) * 0.5, 1.0e-4);
}

// Single-scattered glow from torches, lava and other block emitters in the primary height fog. One
// light is chosen from the same grid/global mixture RIS uses (grid anchored at the camera, where
// near-field glow lives), then the point along the camera segment is sampled equiangularly about
// that light: its 1/d^2 falloff cancels the sampling density, so a single shadow ray gives a
// low-variance glow instead of rare spikes from uniform distance sampling.
float3 localFogInScatter(float3 ro, float3 rd, float segmentLength, inout uint seed,
                         inout uint proposalSeed) {
    float gain = worldPush.fogLocal.x;
    if (gain <= 0.0 || worldPush.lightCount == 0u || pc.lightBufAddr == 0) {
        return float3(0.0, 0.0, 0.0);
    }
    float3 gridLookup = ro;
    if (pc.lightGridCellAddr != 0) {
        gridLookup += (float3(rndf(proposalSeed), rndf(proposalSeed), rndf(proposalSeed)) - 0.5)
                * worldPush.lightGridOrigin.w;
    }
    LightGridCell cell;
    int3 cellCoord;
    bool hasGrid = findLightGridCell(gridLookup, cell, cellCoord);
    float localProbability = hasGrid ? 0.75 : 0.0;
    bool useLocal = hasGrid && rndf(seed) < localProbability;
    uint li;
    selectLightGridLight(cell, useLocal, proposalSeed, li);
    Light lg = ConstPtr<Light>(pc.lightBufAddr)[li];
    float3 le = lightRadiance(lg);
    float3 lightNormal = lightGeometricNormal(lg);
    float area = lightArea(lg);
    float su = rndf(seed) * 2.0 - 1.0;
    float sv = rndf(seed) * 2.0 - 1.0;
    float3 sp = lg.pos + worldPush.lightRebase.xyz
            + su * lightHalfU(lg) + sv * lightHalfV(lg);
    float sourcePdf = proposalPdf(lg, le, cell, cellCoord, localProbability);
    if (sourcePdf <= 0.0 || area <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }

    // Equiangular sample along the camera segment about the light sample point.
    float3 toLight = sp - ro;
    float s0 = dot(toLight, rd);
    float h2 = max(dot(toLight, toLight) - s0 * s0, 0.0);
    float h = max(sqrt(h2), 0.05);
    float theta0 = atan(-s0 / h);
    float theta1 = atan((segmentLength - s0) / h);
    float thetaSpan = theta1 - theta0;
    if (thetaSpan <= 1.0e-5) {
        return float3(0.0, 0.0, 0.0);
    }
    float theta = lerp(theta0, theta1, rndf(seed));
    float s = clamp(s0 + h * tan(theta), 0.0, segmentLength);
    float3 p = ro + rd * s;
    float density = heightFogDensity(p.y, worldPush.fogParams.x,
            worldPush.fogParams.y, worldPush.fogParams.z);
    if (density <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }
    float transmittanceToP = exp(-heightFogOpticalDepth(ro.y, rd.y, s,
            worldPush.fogParams.x, worldPush.fogParams.y, worldPush.fogParams.z));

    float3 toL = sp - p;
    float dist2 = dot(toL, toL);
    if (dist2 < 1.0e-6) {
        return float3(0.0, 0.0, 0.0);
    }
    float dist = sqrt(dist2);
    float3 wi = toL / dist;
    float cosL = max(0.0, dot(lightNormal, -wi));
    if (cosL <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }
    float3 vis = visibility(p, wi, dist * 0.999).transmittance;
    if (max(vis.r, max(vis.g, vis.b)) <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }
    float phase = hg(dot(rd, wi), worldPush.fogParams.w);
    // Equiangular pdf_s = h / (d^2 * thetaSpan); its d^-2 cancels the emitter falloff exactly.
    float distanceWeight = min(thetaSpan / h, 1.0e4);
    float3 irradiance = le * (area * cosL * phase * distanceWeight);
    return worldPush.fogAlbedo * irradiance * vis
            * (gain * transmittanceToP * density / sourcePdf);
}

public float3 tracePath(PathSegment seg, uint2 pix, uint pixelIndex, uint sampleIndex, inout NrdSignal nrd) {
    float3 L = float3(0.0, 0.0, 0.0);
    // NRD split: at the primary surface the path belongs to exactly one lobe (probabilistic selection).
    // Direct lighting at the primary vertex is split analytically into its diffuse and specular halves,
    // but only the selected lobe's half is emitted; the unseen lobe is reconstructed spatially by NRD.
    float3 nrdDiffL = float3(0.0, 0.0, 0.0);
    float3 nrdSpecL = float3(0.0, 0.0, 0.0);
    float nrdDiffHit = 0.0;
    float nrdSpecHit = 0.0;
    // A leaf queued by pass A starts on a dielectric continuation: it is specular from the start.
    int nrdRoute = seg.bounce > 0 ? 1 : 0;
    bool nrdPrimaryPending = seg.bounce == 0;
    bool nrdHitPending = seg.bounce > 0;
    int nrdHitLobe = seg.bounce > 0 ? 1 : 0;
    float3 nrdPrimaryDiffDirect = float3(0.0, 0.0, 0.0);
    float3 nrdPrimarySpecDirect = float3(0.0, 0.0, 0.0);
    float3 ro = seg.ro;
    float3 rd = seg.rd;
    float3 throughput = seg.throughput;
    // Pass A is fixed at one sample per pixel. Decorrelate each Pass B resample here so configured SPP
    // produces independent lighting/BSDF paths from the shared terminal continuation.
    uint seed = seg.seed ^ sampleIndex * 2246822519u;
    seed = pcg(seed);
    float rayConeWidth = seg.rayConeWidth;
    float rayConeSpread = max(seg.rayConeSpread, RAY_CONE_MIN_SPREAD);
    int maxBounces = int(worldPush.maxBounces);
    int rrStart = maxBounces <= 3 ? 1 : 2;
    // RIS emitter NEE: direct lighting from block emitters is active when lights are published and the
    // candidate count is non-zero. Otherwise emitters contribute only when a path hits them.
    bool risOn = worldPush.risCandidates > 0u && worldPush.lightCount > 0u && pc.lightBufAddr != 0;
    // Independent light-proposal RNG. Screen-space coherent selection is intentionally deferred until
    // there is a real presampled RIS tile buffer; direct sharing made tile-shaped lighting noise visible.
    // Measured: making a 16x16 tile share this seed recovers at most 1.3ms, so a future pool should share
    // the POOL rather than the seed — the win is in removing dependent loads, not in coherence.
    uint proposalSeed = pix.x * 1973u + pix.y * 9277u + 26699u
            ^ worldPush.frameIndex * 2654435761u ^ sampleIndex * 2246822519u;
    proposalSeed = pcg(proposalSeed);
    // The medium the segment starts in. For the camera segment that is water when the eye is submerged
    // (so the first ray already carries the right relative index and absorption); for a segment split off
    // a dielectric it is whatever the parent was travelling through.
    MediumStack medium = seg.medium;
    bool waterWaves = (worldPush.flags & 16u) != 0u; // animated wave-normal perturbation
    // Sky-disc gate (see world.rmiss): the sun/moon disc is shown to the primary ray and to rays spawned
    // by a specular/dielectric bounce (mirror reflections + refractions of the sun/moon), but hidden from
    // diffuse-sampled continuation rays — those are already covered by the sun NEE, so the tiny disc
    // would be a double-counted firefly. Reset true on every specular/water bounce, false on a diffuse one.
    bool showCelestial = seg.showCelestial;
    // Pass B treats every hit it sees as one indirect-depth step, regardless of material or selected
    // continuation lobe. Deliberately start at zero instead of seg.bounce: the first hit of either
    // queued split branch is still the primary-terminal shading point. Hits 0 and 1 retain SSS; RIS
    // remains active with its full configured candidate count at every hit. Pass A's primary/interface
    // prefix is outside this SSS quality budget.
    int indirectDepth = 0;
    for (int bounce = seg.bounce; bounce <= maxBounces; bounce++) {
        // Radiance SBT records run any-hit only for true alpha cutout. Translucent/water go straight to
        // closest-hit for dielectric handling. Geometry is double-sided; the chit flips the normal.
        // Primary (bounce 0) is the camera ray (CULL_PRIMARY): sees particles but not the first-person
        // player. Bounce rays are secondary (CULL_SECONDARY): exclude particles, include the player.
#ifdef CAUSTICA_ENABLE_EXT_SER
        // SER lifetime phase: keep paths that are not roulette-eligible, paths that may terminate via
        // roulette, and paths guaranteed to end at the bounce cap in separate coherence groups.
        uint pathPhaseHint = bounce >= maxBounces ? 2u : (bounce >= rrStart ? 1u : 0u);
        traceRadianceReordered(bounce == 0 ? CULL_PRIMARY : CULL_SECONDARY, ro, 0.0, rd, 10000.0,
                               showCelestial, rayConeWidth, rayConeSpread, pathPhaseHint);
#else
        traceRadiance(bounce == 0 ? CULL_PRIMARY : CULL_SECONDARY, ro, 0.0, rd, 10000.0,
                      showCelestial, rayConeWidth, rayConeSpread);
#endif

        if (nrdHitPending) {
            float firstHit = payload.hitT >= 0.0 ? payload.hitT : NRD_HIT_MISS;
            if (nrdHitLobe == 0) {
                nrdDiffHit = firstHit;
            } else {
                nrdSpecHit = firstHit;
            }
            nrdHitPending = false;
        }

        if (payload.hitT < 0.0) {
            // A ray still in water should leave through a water interface. A miss instead means the
            // streamed/open volume has no known exit; do not reinterpret that unknown region as air
            // and reveal sky.
            if (medium.current.water) {
                break;
            }

            // world.rmiss writes sky radiance (gradient + sun/moon disc + stars) into the payload's
            // surface words as a full float3, so this is absolute scene units with nothing to undo. The
            // packed show-celestial flag decides whether this path segment may see the bright disc.
            float3 sky = payloadSky();
            L += throughput * sky; // escaped to sky
            if (nrdPrimaryPending) {
                // Primary ray never hit geometry: sky radiance is treated as an unoccluded diffuse lobe.
                nrdDiffL += throughput * sky;
                nrdDiffHit = NRD_HIT_MISS;
                nrdPrimaryPending = false;
            } else if (nrdRoute == 0) {
                nrdDiffL += throughput * sky;
            } else {
                nrdSpecL += throughput * sky;
            }
            break;
        }

        // Beer–Lambert: attenuate along the segment just travelled by the medium it lay inside. Applies
        // to every hit reached while inside a volume dielectric (its own exit face, or whatever content
        // lies within it), shifting the transmitted radiance with distance. Air's extinction is zero, so
        // the ordinary case costs one comparison.
        if (any(medium.current.extinction > 0.0)) {
            throughput *= exp(-medium.current.extinction * payload.hitT);
        }

        // Height fog + single-scattered celestial light along the primary camera segment. Only bounce 0
        // contributes the camera's air column, and underwater segments are already handled by the medium
        // stack, so the fog is an air-only primary-segment term attached to the pixel the denoisers key on.
        if (bounce == 0 && worldPush.fogScatter.w > 0.0 && !medium.current.water) {
            float fogDistance = payload.hitT;
            float opticalDepth = heightFogOpticalDepth(ro.y, rd.y, fogDistance,
                    worldPush.fogParams.x, worldPush.fogParams.y, worldPush.fogParams.z);
            float fogTransmittance = exp(-opticalDepth);
            float scatteredFraction = 1.0 - fogTransmittance;
            if (scatteredFraction > 0.0) {
                // Ambient term: the sky dome in the view direction, so distant terrain fades toward the
                // sky it sits against instead of a flat fog colour.
                SkyState fogSky = skyState(worldPush);
                float3 ambientRadiance = bt709ToAcesCg(
                        skyDomeRadiance(rd, fogSky, skyViewLut) + fogSky.airglowLuminance);
                // Direct term: single-scattered dominant body light through the HG phase. One jittered
                // shadow probe along the segment supplies visibility; averaging over frames and pixels
                // turns the binary probe into soft shafts through leaves and openings.
                float3 directRadiance = float3(0.0, 0.0, 0.0);
                if (worldPush.fogScatter.x > 0.0) {
                    float3 fogLightDir = celestialLight.dir;
                    float fogPhase = hg(dot(rd, fogLightDir), worldPush.fogParams.w);
                    float fogShade = 1.0;
                    float cloudShade = 1.0;
                    bool needProbe = (worldPush.fogScatter.z > 0.0
                            && luminance(celestialLight.illuminance) > 1.0e-6)
                            || worldPush.cloudParams.x > 0.5;
                    if (needProbe) {
                        float probeDistance = rndf(seed) * fogDistance;
                        float3 probe = ro + rd * probeDistance;
                        if (worldPush.fogScatter.z > 0.0 && luminance(celestialLight.illuminance) > 1.0e-6) {
                            float3 vis = visibility(probe, fogLightDir, 10000.0).transmittance;
                            fogShade = lerp(1.0, clamp(luminance(vis), 0.0, 1.0), worldPush.fogScatter.z);
                        }
                        cloudShade = cloudShadowAt(probe);
                    }
                    directRadiance = fogPhase * fogShade * cloudShade * celestialLight.illuminance;
                }
                float3 inScatter = scatteredFraction * worldPush.fogAlbedo
                        * (ambientRadiance * worldPush.fogScatter.y
                           + directRadiance * worldPush.fogScatter.x);
                L += throughput * inScatter;
                nrdDiffL += throughput * inScatter;
            }
            float3 localInScatter = localFogInScatter(ro, rd, fogDistance, seed, proposalSeed);
            L += throughput * localInScatter;
            nrdDiffL += throughput * localInScatter;
            throughput *= fogTransmittance;
        }

        float3 n = payloadNormal(); // oriented toward the incoming ray by the closest-hit
        float3 hitPos = ro + rd * payload.hitT;
        rayConeWidth = max(rayConeWidth + rayConeSpread * max(payload.hitT, 0.0), RAY_CONE_MIN_WIDTH);
        uint material = payloadMaterial();
        int hitDepth = indirectDepth++;

        // ---- Dielectric interface: water, stained glass, ice. ONE handler and one behaviour — every
        // dielectric is a volume. Fresnel from the relative index across the face, then reflect or
        // refract; no diffuse response and no sun NEE, because the surface is specular. Transmission
        // pushes or pops a participating medium, and the segment travelled inside it is attenuated by
        // that medium's extinction rather than by a tint multiply at the interface.
        //
        // Water is the only material that adds anything: the animated wave normal, and a medium marked
        // for the caustic term. Which side of the face we are on comes from the geometry
        // (payloadDielectricEntering), so a stray or missing face cannot desync the medium for the rest
        // of the path.
        if (material == MATERIAL_WATER || material == MATERIAL_DIELECTRIC) {
            // A dielectric has no local shading term. At the path cap its continuation cannot be traced,
            // so avoid computing an unused Fresnel choice, medium update, and roulette step.
            if (bounce >= maxBounces) {
                if (nrdPrimaryPending) {
                    nrdDiffL += nrdPrimaryDiffDirect;
                    nrdPrimaryPending = false;
                }
                break;
            }
            if (nrdPrimaryPending) {
                // A dielectric primary surface is purely specular: reflection and refraction both live in
                // the specular lobe, so the whole continuation (and its first hit distance) is specular.
                nrdPrimaryPending = false;
                nrdRoute = 1;
                nrdHitPending = true;
                nrdHitLobe = 1;
            }
            bool isWater = material == MATERIAL_WATER;
            bool entering = payloadDielectricEntering();
            float3 tint = payloadAlbedo();
            float transmission = clamp(payloadTransmission(), 0.0, 1.0);

            // Ripple the (near-flat) surface normal before any Fresnel/guide use → glints, broken
            // reflections, wobbling refraction. The wave domain is world-stable: rebased hit XZ plus the
            // pushed anchor (terrain origin mod 4096) survives the per-move terrain rebase.
            float3 geometricNormal = n; // unrippled; ray origins offset along this
            if (isWater && waterWaves) {
                float2 waterDomain = hitPos.xz + worldPush.waterAnchor.xy;
                float waterFootprint = rayConeWidth / max(abs(dot(-rd, geometricNormal)), 0.2);
                n = applyWaterWaves(geometricNormal, waterDomain,
                                    worldPush.waterParams.w, waterFootprint);
            }

            // The medium this face opens into, and the one it returns to on the way out — which is what
            // the stack remembers.
            Medium entered = makeDielectricMedium(isWater, max(payloadIor(), 1.0), tint, transmission);
            float etaI = medium.current.ior;
            float etaT = entering ? entered.ior : medium.outer.ior;

            float cosI = clamp(dot(-rd, n), 0.0, 1.0);
            float F = fresnelDielectric(cosI, etaI, etaT);
            float3 transmittedDir = refract(rd, n, etaI / etaT);
            // The translucent terrain layer is recessed by TRANSLUCENT_INSET (RtTerrainMesher), so a
            // glass/ice face touching a slab or stair sits a hair behind that neighbour's surface. A full
            // SURF_BIAS would restart the transmitted ray past the neighbour and see through it. Water
            // comes from the fluid mesher, which applies no inset, so it takes the ordinary bias.
            float transmitBias = isWater ? SURF_BIAS : INSET_TRANSMIT_BIAS;

            bool chooseReflection = rndf(seed) < F;
            if (chooseReflection) {
                rd = reflect(rd, n);
                ro = offsetSurfaceOrigin(hitPos, geometricNormal, rd, SURF_BIAS);
            } else {
                if (dot(transmittedDir, transmittedDir) <= 0.0) break; // TIR with F < 1 cannot happen
                rd = normalize(transmittedDir);
                ro = offsetSurfaceOrigin(hitPos, geometricNormal, rd, transmitBias);
                // Crossing into or out of the volume. Absorption is the medium's job from here, so the
                // tint is NOT also multiplied into the throughput — that would double-count it.
                if (entering) {
                    mediumPush(medium, entered);
                } else {
                    mediumPop(medium);
                }
            }
            showCelestial = true; // specular interface: the continuation ray may see the sun/moon disc
            if (bounce >= rrStart) {
                float q = clamp(max(throughput.r, max(throughput.g, throughput.b)), 0.02, 1.0);
                if (rndf(seed) > q) {
                    break;
                }
                throughput /= q;
            }
            continue;
        }

        // Particles (material == 2): camera-facing receiver billboard. The instance mask keeps particles
        // off secondary rays, so this only fires at bounce 0; they receive direct light and one diffuse
        // path continuation into the scene, but never appear in shadows/reflections/GI or emit radiance.
        if (material == MATERIAL_PARTICLE) {
            float3 albedo = payloadAlbedo();

            float3 lightDir = celestialLight.dir;
            float lightHalfAngle = celestialLight.halfAngle;
            if (lightHalfAngle > 0.0) {
                lightDir = sampleSquare(lightDir, lightHalfAngle, seed);
            }
            // Billboards are effectively two-sided receivers. Bias from the side facing the light; shadow
            // rays exclude particles anyway, but this keeps the origin sane when the light is behind the
            // camera side.
            float signedNdl = dot(n, lightDir);
            float ndl = abs(signedNdl);
            if (ndl > 0.0) {
                float3 shadowOrigin = hitPos + (signedNdl >= 0.0 ? n : -n) * SURF_BIAS;
                float3 vis = visibility(shadowOrigin, lightDir, 10000.0).transmittance;
                float3 sunIlluminance = celestialLight.illuminance * cloudShadowAt(hitPos);
                float3 shadowFree = throughput * albedo * INV_PI * sunIlluminance * ndl;
                bool extractShadow = (worldPush.flags & FLAG_NRD_SHADOW_SPLIT) != 0u
                        && !medium.current.water && nrdShadowExtractable(vis);
                if (extractShadow) {
                    nrd.shadowTermSum += shadowFree;
                    if (sampleIndex == 0u) {
                        nrd.penumbra = nrdPenumbraRadius(
                                shadowHitDistance(shadowOrigin, lightDir, 10000.0), lightHalfAngle);
                    }
                } else if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
                    float3 term = shadowFree * vis;
                    L += term;
                    if (nrdPrimaryPending) {
                        nrdPrimaryDiffDirect += term;
                    } else if (nrdRoute == 0) {
                        nrdDiffL += term;
                    } else {
                        nrdSpecL += term;
                    }
                }
            }

            // RIS direct lighting from block emitters (lava, glowstone, torches, ...) — same reservoir
            // sampler as terrain/entities, but two-sided: a billboard has no back face, so light
            // striking either side of the quad should still land (matches the sun/moon NEE above).
            if (risOn) {
                float3 v = -rd;
                Reservoir r = risInitial(hitPos, n, v, rd, albedo, float3(0.0, 0.0, 0.0), 1.0,
                                         true, 0.0, seed, proposalSeed);
                float3 term = throughput * shadeReservoir(r, hitPos, n, v, rd, albedo, float3(0.0, 0.0, 0.0), 1.0,
                                                 true, 0.0);
                L += term;
                if (nrdPrimaryPending) {
                    nrdPrimaryDiffDirect += term;
                } else if (nrdRoute == 0) {
                    nrdDiffL += term;
                } else {
                    nrdSpecL += term;
                }
            }

            if (bounce >= maxBounces) {
                if (nrdPrimaryPending) {
                    nrdDiffL += nrdPrimaryDiffDirect;
                    nrdPrimaryPending = false;
                }
                break;
            }
            if (nrdPrimaryPending) {
                // Particle billboards are diffuse receivers.
                nrdPrimaryPending = false;
                nrdRoute = 0;
                nrdHitPending = true;
                nrdHitLobe = 0;
            }
            throughput *= albedo;
            ro = hitPos + n * SURF_BIAS;
            rd = cosineDir(n, seed);
            rayConeSpread = max(rayConeSpread, RAY_CONE_DIFFUSE_SPREAD);
            showCelestial = false; // diffuse receiver: direct sun/moon was handled by NEE above
            continue;
        }

        float3 albedo = payloadAlbedo();
        float sss = payloadSss(); // LabPBR SSS strength (0 when absent)
        float3 p = hitPos + n * SURF_BIAS;
        float3 v = -rd; // view direction (toward the camera / incoming ray)

        // Material split. Metals tint F0 by albedo and have no diffuse lobe; dielectrics use a fixed
        // 0.04 F0, sourced from the chit (LabPBR custom/metal F0, or the dielectric default it applies).
        float rough = clamp(payloadRoughness(), 0.0, 1.0);
        float metal = clamp(payloadMetalness(), 0.0, 1.0);
        // Unresolvably tight lobes become exact delta mirrors; everything else keeps its authored value.
        // Snapping to 0 also propagates into the guide buffers, which is what tells RR to hold the
        // reflection sharp instead of accumulating it as a glossy lobe.
        bool exactSpecular = isDeltaAlpha(rough);
        rough = exactSpecular ? 0.0 : rough;
        float3 diffAlb = albedo * (1.0 - metal);
        float3 F0 = payload.f0;

        // Rain/snow surface response (weatherParams). Wetness darkens porous albedo and fills
        // micro-roughness; snow cover replaces upward faces with a bright rough layer; standing water
        // pools on exposed flat ground into smooth low-F0 puddles. Only primary hits trace an upward sky
        // ray to find shelter; secondary bounces assume exposure so reflections see the same wet world.
        float winterMix = saturate(worldPush.weatherParams.x);
        float snowMix = saturate(worldPush.weatherParams.y);
        if ((winterMix > 0.001 || snowMix > 0.001) && payloadEmission() <= 0.0 && !medium.current.water) {
            float exposure = 1.0;
            if (bounce == 0) {
                float3 upVis = skyVisibility(hitPos + n * SURF_BIAS + float3(0.0, 0.01, 0.0),
                        float3(0.0, 1.0, 0.0), 128.0).transmittance;
                exposure = saturate(luminance(upVis));
            }
            bool foliage = payloadFoliage();
            bool entity = payloadEntity();
            float2 pxz = hitPos.xz + worldPush.waterAnchor.xy + float2(0.0, hitPos.y * 0.37);
            // Snow: settles in irregular patches on upward faces and keeps part of the underlying albedo
            // pattern, so it reads as uneven cover rather than a uniform white repaint.
            float snowTop = saturate((n.y - 0.55) / 0.45);
            float snowMask = 0.0;
            if (!foliage && !entity && snowTop > 0.0) {
                float snowPattern = 0.55 * weatherNoise2(pxz * 0.21 + 3.7)
                        + 0.45 * weatherNoise2(pxz * 0.67 + 9.1);
                float snowCover = saturate(snowMix * exposure * snowTop * (0.15 + 1.4 * snowPattern));
                snowMask = smoothstep(0.32, 0.72, snowCover) * 0.85;
            }
            float wetMask = saturate(winterMix * exposure) * (1.0 - snowMask);
            // Wet porous surfaces darken and their roughness collapses toward a water film.
            float wetBern = saturate(wetMask * 0.9);
            albedo *= lerp(1.0, 0.62, wetBern);
            float wetRough = lerp(rough, min(rough, 0.10), wetBern * 0.85);
            float wetMetal = metal * (1.0 - 0.25 * wetBern);
            float3 wetF0 = lerp(F0, float3(0.02, 0.02, 0.02), entity ? 0.0 : wetBern * 0.5);
            rough = wetRough;
            metal = wetMetal;
            F0 = wetF0;
            if (snowMask > 0.0) {
                float3 snowAlbedo = float3(0.72, 0.76, 0.82) * (0.78 + 0.42 * luminance(albedo));
                albedo = lerp(albedo, snowAlbedo, snowMask);
                rough = lerp(rough, 0.85, snowMask);
                metal *= 1.0 - snowMask;
                F0 = lerp(F0, float3(0.04, 0.04, 0.04), snowMask);
            }
            // Puddles: small disconnected pools clustered in low basins instead of a uniform sheet. The
            // basin octave decides where water gathers at all; the ripple octaves cut those areas into
            // individual pools about a block or two across.
            if (!foliage && !entity && snowMask < 0.99) {
                float puddleStrength = saturate(worldPush.weatherParams.w);
                float topness = saturate((n.y - 0.88) / 0.10);
                float wetReady = saturate((wetMask - 0.25) / 0.55);
                if (puddleStrength > 0.0 && topness > 0.0 && wetReady > 0.0) {
                    float basin = weatherNoise2(pxz * 0.055 + 2.3);
                    float ripples = 0.55 * weatherNoise2(pxz * 0.58)
                            + 0.45 * weatherNoise2(pxz * 1.37 + 11.7);
                    float threshold = lerp(1.0, 0.56, puddleStrength) + (basin - 0.55) * 0.55;
                    float puddle = smoothstep(threshold - 0.05, threshold + 0.05, ripples)
                            * topness * wetReady * (1.0 - snowMask);
                    diffAlb *= 1.0 - 0.55 * puddle;
                    rough = lerp(rough, 0.015, puddle);
                    metal *= 1.0 - puddle;
                    F0 = lerp(F0, float3(0.02, 0.02, 0.02), puddle);
                }
            }
            diffAlb = albedo * (1.0 - metal);
        }

        // Emissive surfaces (lava, glowstone, torches, ...) add radiance directly, colored by albedo.
        // RIS emitter NEE: the direct-hit emission term is gated only for emitters RIS actually samples
        // (payload emitter-in-list bit) — and then only off diffuse continuation rays (showCelestial
        // false), which the previous vertex's RIS already accounted for; the primary ray and
        // specular/dielectric bounces (showCelestial true) still add it, since no emitter NEE happened
        // along those. Emitters NOT in the light buffer (sparse/sub-threshold footprints, entities) are
        // never NEE-sampled, so they always gather — bit-identical to the no-NEE path, no energy lost.
        // Emission is already the full HDR luminance (look-package baseline or absolute cd/m² override
        // multiplier baked in Java at material-compile time — see MaterialHeader.features packing).
        float emission = payloadEmission();
        // One gate drives both the RIS call below and the direct-hit emission suppression here. They must
        // agree: gateEmitter exists only because RIS already accounted for this emitter, so a bounce where
        // RIS is skipped must also gather emission directly or that light is lost outright.
        bool gateEmitter = risOn && payloadEmitterInList();
        if (emission > 0.0 && (!gateEmitter || showCelestial)) {
            float3 term = throughput * albedo * emission;
            L += term;
            if (nrdPrimaryPending) {
                nrdPrimaryDiffDirect += term;
            } else if (nrdRoute == 0) {
                nrdDiffL += term;
            } else {
                nrdSpecL += term;
            }
        }

        // NEE: direct light from the dominant celestial body (sun by day, moon by night) — Lambert
        // diffuse + GGX specular, one shadow ray. Jitter the light direction within its square angular
        // extent (celestialLight.halfAngle) so the shadow ray samples the light's quad — soft penumbrae
        // over accumulation. The same sampled direction drives ndl, the shadow ray, and the specular
        // half-vector.
        float3 lightDir = celestialLight.dir;
        float lightHalfAngle = celestialLight.halfAngle;
        if (lightHalfAngle > 0.0) {
            lightDir = sampleSquare(lightDir, lightHalfAngle, seed);
        }
        float3 sunIlluminance = celestialLight.illuminance * cloudShadowAt(hitPos);
        float ndl = max(0.0, dot(n, lightDir));
        if (ndl > 0.0) {
            VisibilityResult shadow = visibility(p, lightDir, 10000.0);
            float3 vis = shadow.transmittance;
            // Underwater receiver whose shadow ray crossed a water surface: scale the direct light by
            // the wave-refraction caustic at the exit point. Focusing scales the incident irradiance,
            // so it applies to the whole NEE term (diffuse + specular).
            if (medium.current.water && waterWaves && shadow.waterHitT > 0.0) {
                vis *= waterCaustic(p + lightDir * shadow.waterHitT, lightDir, shadow.waterHitT);
            }
            float3 diffBrdf = diffAlb * INV_PI; // Lambertian diffuse (f = albedo/PI)
            float3 h = normalize(lightDir + v);
            float ndh = max(0.0, dot(n, h));
            float ndv = max(1.0e-4, dot(n, v));
            float vdh = max(0.0, dot(v, h));
            float D = ggxD(ndh, rough);
            float G = ggxG1(ndv, rough) * ggxG1(ndl, rough); // separable Smith masking
            float3 F = fresnelSchlick(vdh, F0);
            float3 specBrdf = (D * G) * F / (4.0 * ndv * ndl); // Cook–Torrance specular
            float3 shadowFree = throughput * (diffBrdf + specBrdf) * sunIlluminance * ndl;
            // SIGMA shadow split (primary surface only, binary shadows only): the unshadowed term and a
            // penumbra ray feed NRD SIGMA; the denoised shadow is multiplied back in the NRD composite.
            bool extractShadow = bounce == 0 && (worldPush.flags & FLAG_NRD_SHADOW_SPLIT) != 0u
                    && !medium.current.water && nrdShadowExtractable(vis);
            if (extractShadow) {
                nrd.shadowTermSum += shadowFree;
                if (sampleIndex == 0u) {
                    nrd.penumbra = nrdPenumbraRadius(
                            shadowHitDistance(p, lightDir, 10000.0), lightHalfAngle);
                }
            } else if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
                float3 diffTerm = throughput * diffBrdf * sunIlluminance * ndl * vis;
                float3 specTerm = throughput * specBrdf * sunIlluminance * ndl * vis;
                L += diffTerm + specTerm;
                if (nrdPrimaryPending) {
                    nrdPrimaryDiffDirect += diffTerm;
                    nrdPrimarySpecDirect += specTerm;
                } else if (nrdRoute == 0) {
                    nrdDiffL += diffTerm + specTerm;
                } else {
                    nrdSpecL += diffTerm + specTerm;
                }
            }
        }

        // RIS direct lighting from block emitters (single-frame only, no temporal reservoir reuse).
        // Front lobe + SSS backlighting are resampled together and share ONE shadow ray — a light can
        // only be in front of n or behind it, never both, so combining them into one target function is
        // exact, not an approximation. The SSS term is gated off past MAX_SSS_INDIRECT_DEPTH by passing
        // sss=0 there (falls back to plain front-only RIS).
        if (risOn) {
            float activeSss = hitDepth <= MAX_SSS_INDIRECT_DEPTH ? sss : 0.0;
            Reservoir r = risInitial(hitPos, n, v, rd, diffAlb, F0, rough, false, activeSss,
                                     seed, proposalSeed);
            float3 term = throughput * shadeReservoir(r, hitPos, n, v, rd, diffAlb, F0, rough, false,
                                             activeSss);
            L += term;
            if (nrdPrimaryPending) {
                nrdPrimaryDiffDirect += term;
            } else if (nrdRoute == 0) {
                nrdDiffL += term;
            } else {
                nrdSpecL += term;
            }
        }

        // Thin-surface SSS transmission. Light entering from the back face scatters through toward the
        // viewer via a forward-biased HG phase (leaves/grass backlit by the sun glow when you look
        // through them toward the light source). Shadow ray fires from the back face to avoid
        // self-occlusion. cosT = dot(lightDir, rd): rd tracks the ray toward the sun when the sun is
        // behind the slab, giving cosT ≈ 1 → forward-scatter peak.
        if (sss > 0.0 && hitDepth <= MAX_SSS_INDIRECT_DEPTH) {
            float backNdl = max(0.0, dot(-n, lightDir));
            if (backNdl > 0.0) {
                VisibilityResult shadowBack = visibility(hitPos - n * SURF_BIAS, lightDir, 10000.0);
                float3 visB = shadowBack.transmittance;
                // Same caustic as the front-face NEE — underwater kelp/seagrass transmission should
                // flicker with the same light bands as the floor around it.
                if (medium.current.water && waterWaves && shadowBack.waterHitT > 0.0) {
                    visB *= waterCaustic(hitPos + lightDir * shadowBack.waterHitT,
                                         lightDir, shadowBack.waterHitT);
                }
                if (max(visB.r, max(visB.g, visB.b)) > 0.0) {
                    float cosT = dot(lightDir, rd);
                    float3 term = throughput * diffAlb * sss * SSS_STRENGTH * hg(cosT, SSS_G) * backNdl * sunIlluminance * visB;
                    L += term;
                    if (nrdPrimaryPending) {
                        nrdPrimaryDiffDirect += term;
                    } else if (nrdRoute == 0) {
                        nrdDiffL += term;
                    } else {
                        nrdSpecL += term;
                    }
                }
            }
        }

        // Preserve all local lighting at the terminal hit, but do not sample a continuation that the
        // bounce loop cannot trace.
        if (bounce >= maxBounces) {
            if (nrdPrimaryPending) {
                nrdDiffL += nrdPrimaryDiffDirect;
                nrdPrimaryPending = false;
            }
            break;
        }

        // Indirect continuation: importance-sample the diffuse OR the GGX specular lobe, chosen by their
        // relative reflectance.
        float ps = exactSpecular && luminance(diffAlb) <= 1.0e-6
                       ? 1.0
                       : clamp(luminance(F0) / (luminance(F0) + luminance(diffAlb) + 1.0e-4), 0.1, 0.9);
        if (rndf(seed) < ps) {
            float3 l;
            if (exactSpecular) {
                // Authored zero is a delta distribution, not a narrow finite GGX lobe. This avoids the
                // degenerate VNDF at alpha=0 and preserves a genuinely sharp reflection without a floor.
                l = reflect(rd, n);
                throughput *= fresnelSchlick(clamp(dot(n, v), 0.0, 1.0), F0) / ps;
            } else {
                float3 h = sampleGGXVNDF(n, v, rough, seed);
                l = reflect(rd, h); // rd = -v: reflect the incoming ray about the microfacet normal
                float ndl2 = dot(n, l);
                if (ndl2 <= 0.0) {
                    if (nrdPrimaryPending) {
                        nrdDiffL += nrdPrimaryDiffDirect;
                        nrdPrimaryPending = false;
                    }
                    break; // microfacet reflects below the surface: terminate this path
                }
                // VNDF + separable Smith ⇒ weight = F · G2/G1(v) = F · G1(l); divide by the lobe pdf ps.
                float3 F = fresnelSchlick(max(0.0, dot(v, h)), F0);
                throughput *= F * ggxG1(ndl2, rough) / ps;
                rayConeSpread = max(rayConeSpread, rough * RAY_CONE_GLOSSY_SPREAD_SCALE);
            }
            ro = p;
            rd = l;
            showCelestial = true; // specular lobe: this ray is a (glossy) mirror — show the disc
            if (nrdPrimaryPending) {
                nrdPrimaryPending = false;
                nrdRoute = 1;
                nrdSpecL += nrdPrimarySpecDirect;
                nrdHitPending = true;
                nrdHitLobe = 1;
            }
        } else {
            throughput *= diffAlb / (1.0 - ps);
            ro = p;
            rd = cosineDir(n, seed);
            rayConeSpread = max(rayConeSpread, RAY_CONE_DIFFUSE_SPREAD);
            showCelestial = false; // diffuse lobe: disc covered by NEE, hide it (anti-firefly)
            if (nrdPrimaryPending) {
                nrdPrimaryPending = false;
                nrdRoute = 0;
                nrdDiffL += nrdPrimaryDiffDirect;
                nrdHitPending = true;
                nrdHitLobe = 0;
            }
        }

        // Russian roulette on deeper bounces: survive with prob = max channel, rescale survivors.
        if (bounce >= rrStart) {
            float q = clamp(max(throughput.r, max(throughput.g, throughput.b)), 0.02, 1.0);
            if (rndf(seed) > q) {
                break;
            }
            throughput /= q;
        }
    }
    nrd.diffRadiance += nrdDiffL;
    nrd.specRadiance += nrdSpecL;
    if (nrdDiffHit > 0.0) {
        nrd.diffHitSum += nrdDiffHit;
        nrd.diffHitCount += 1.0;
    }
    if (nrdSpecHit > 0.0) {
        nrd.specHitSum += nrdSpecHit;
        nrd.specHitCount += 1.0;
    }
    return L;
}

[shader("raygeneration")]
void main() {
    worldPush = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    // Derive this dispatch's directional light once. The same transmittance LUT drives terrain lighting
    // and the visible sun/moon, keeping atmospheric tint consistent across both consumers.
    celestialLight = dominantCelestialLight(skyState(worldPush), transmittanceLut);
    // The path integral is ACEScg end to end; sky.slang works in linear BT.709, so this is the one seam.
    celestialLight.illuminance = bt709ToAcesCg(celestialLight.illuminance);
    uint2 dispatchIndex = DispatchRaysIndex().xy;
    uint2 dimensions = DispatchRaysDimensions().xy;
    int2 pix = int2(dispatchIndex);
    uint spp = max(worldPush.spp, 1u);
    uint pixelIndex = dispatchIndex.y * dimensions.x + dispatchIndex.x;
    ConstPtr<PackedPathSegment> queue = ConstPtr<PackedPathSegment>(pc.pathQueueAddr);
    float3 frameRadiance = float3(0.0, 0.0, 0.0);
    NrdSignal nrd = {};
    uint recordIndex = pixelIndex;
    for (uint leaf = 0u; leaf < MAX_PATH_SEGMENTS; ++leaf) {
        PackedPathSegment packed = queue[recordIndex];
        PathSegment segment = unpackPathSegment(packed);
        for (uint s = 0u; s < spp; ++s) {
            frameRadiance += tracePath(segment, uint2(pix), pixelIndex, s + leaf * spp, nrd);
        }
        if (packed.nextRecord == PATH_NO_NEXT) {
            break;
        }
        recordIndex = packed.nextRecord;
    }
    // Pre-exposure is applied here and nowhere else: the entire path-traced result above is in absolute
    // scene units, and only the fp16 store is normalized.
    //
    // outImage is rgba16f, so anything over 65504 would round to +inf and propagate as NaN
    // through the denoiser. Pre-exposed, it only bites when a pixel would render >65504x mid-grey — the
    // sun mid-transition, a firefly off a tiny emitter — and ACES 2.0 renders anything a few EV over
    // white as white, so it costs nothing visible.
    float3 stored = frameRadiance * (worldPush.preExposure / float(spp));
    outImage[pix] = float4(clamp(stored, float3(0.0), float3(HALF_MAX)), 1.0);
    // Raw NRD split signals at render resolution, pre-exposed to match the trace color. Raw hit
    // distances stay in world units; RtNrd's prepare pass normalizes them against viewZ.
    float nrdScale = worldPush.preExposure / float(spp);
    float diffHit = nrd.diffHitCount > 0.0 ? nrd.diffHitSum / nrd.diffHitCount : 0.0;
    float specHit = nrd.specHitCount > 0.0 ? nrd.specHitSum / nrd.specHitCount : 0.0;
    nrdDiffSignal[pix] = float4(clamp(nrd.diffRadiance * nrdScale, float3(0.0), float3(HALF_MAX)), diffHit);
    nrdSpecSignal[pix] = float4(clamp(nrd.specRadiance * nrdScale, float3(0.0), float3(HALF_MAX)), specHit);
    nrdShadowTerm[pix] = float4(clamp(nrd.shadowTermSum * nrdScale, float3(0.0), float3(HALF_MAX)), 0.0);
    nrdPenumbra[pix] = nrd.penumbra;
}
