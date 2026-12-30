package dev.sift.imaging

import dev.sift.model.ContentClass
import dev.sift.model.GradeSettings
import dev.sift.model.QualityGate
import dev.sift.testing.SyntheticFrames
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.math.abs

/**
 * §6.7 and §14.2 — the skin-anchored portrait grade and its guard rail.
 */
class PortraitGradeTest {

    private val settings = GradeSettings.VALIDATED_DEFAULTS

    private fun gradedSkin(
        skinRgb: Triple<Int, Int, Int>,
        settingsOverride: GradeSettings = settings,
    ): Pair<Triple<Float, Float, Float>, dev.sift.model.DerivedParams.PortraitParams> {
        val image = SyntheticFrames.toWorkingSpace(SyntheticFrames.portrait(skinRgb = skinRgb))
        val analysis = FrameAnalyzer.analyze(image)
        val result = PortraitGrade.apply(image, analysis, settingsOverride)

        // Re-measure the graded frame the same way the gate does.
        val after = FrameAnalyzer.analyze(image)
        val measured = after.skinMedianLab
        assertNotNull(measured, "graded frame lost its skin mask entirely")
        return measured!! to result.params
    }

    @Test
    @DisplayName("A warm subject converges onto the §6.7 target in at most 6 iterations")
    fun convergesOnTarget() {
        val (_, params) = gradedSkin(Triple(232, 160, 120))

        assertTrue(
            params.iterations <= GradeSettings.MAX_PORTRAIT_ITERATIONS,
            "ran ${params.iterations} iterations, spec caps at 6",
        )
        assertTrue(params.converged, "did not converge; final skin was ${params.finalSkinLabString()}")

        // Damped at 0.7 the residual after n passes is 0.3^n of the initial
        // error, so three or four passes is the expected behaviour (§6.7).
        assertTrue(
            params.iterations in 1..4,
            "expected 3-4 passes with damping 0.7, got ${params.iterations}",
        )

        assertEquals(settings.portraitTargetL, params.finalSkinL, 0.5f, "final skin L*")
        assertEquals(settings.portraitTargetA, params.finalSkinA, 0.5f, "final skin a*")
        assertEquals(settings.portraitTargetB, params.finalSkinB, 0.5f, "final skin b*")
    }

    /**
     * §14.2 — the guard rail. Across a spread of starting skin tones, every
     * graded output lands with `b* ∈ [15,22]`. Zero silent violations.
     */
    @Test
    @DisplayName("Guard rail: graded skin b* lands in [15,22] across a spread of subjects")
    fun guardRailHolds() {
        val subjects = listOf(
            Triple(240, 200, 180), // very fair
            Triple(232, 160, 120), // warm
            Triple(222, 168, 140), // neutral fair
            Triple(198, 140, 110),
            Triple(168, 118, 92),
            Triple(140, 96, 74), // deeper
            Triple(206, 156, 148), // cool / pink
            Triple(214, 176, 132), // yellow-leaning
        )

        val violations = mutableListOf<String>()
        for (subject in subjects) {
            val (_, params) = gradedSkin(subject)
            val b = params.finalSkinB
            if (b < GradeSettings.SKIN_B_GUARD_MIN || b > GradeSettings.SKIN_B_GUARD_MAX) {
                violations += "$subject -> b* $b"
            }
        }
        assertTrue(violations.isEmpty(), "guard-rail violations: $violations")
    }

    /**
     * The single most important constraint in the document (§6.7).
     *
     * A portrait shot against a strongly coloured wall must receive **one**
     * correction, derived from skin. If a grey-world pass were also running, the
     * wall would drag the correction and the skin would end up cooled twice —
     * the failure that drove b* to about 7 and produced an ill, grey subject.
     * The test states it as an outcome: the skin lands on target regardless of
     * what colour the background is.
     */
    @Test
    @DisplayName("No second white balance: background colour does not shift the skin result")
    fun backgroundDoesNotDoubleCorrect() {
        val skin = Triple(226, 166, 134)
        val neutralBackground = Triple(96, 96, 96)
        val warmBackground = Triple(150, 96, 60) // terracotta wall
        val coolBackground = Triple(60, 96, 150)

        val results = listOf(neutralBackground, warmBackground, coolBackground).map { background ->
            val image = SyntheticFrames.toWorkingSpace(
                SyntheticFrames.portrait(skinRgb = skin, backgroundRgb = background),
            )
            val analysis = FrameAnalyzer.analyze(image)
            PortraitGrade.apply(image, analysis, settings).params
        }

        for (params in results) {
            assertEquals(settings.portraitTargetB, params.finalSkinB, 0.6f, "skin b* moved with background")
        }
        val spread = results.maxOf { it.finalSkinB } - results.minOf { it.finalSkinB }
        assertTrue(
            spread < 0.5f,
            "skin b* varied by $spread across background colours; " +
                "something other than the skin measurement is influencing the correction",
        )
    }

    @Test
    @DisplayName("The correction is global, not masked: background moves by the same delta as skin")
    fun correctionIsAppliedGlobally() {
        val image = SyntheticFrames.toWorkingSpace(
            SyntheticFrames.portrait(skinRgb = Triple(232, 160, 120)),
        )
        val before = image.copy()
        val analysis = FrameAnalyzer.analyze(image)
        val result = PortraitGrade.apply(image, analysis, settings)

        // Sample a background pixel far from the face and confirm it moved by
        // the same LAB delta the skin did. If the correction were applied
        // through the mask this delta would be zero and the frame would blotch
        // at the mask boundary.
        ColorSpaces.linearToLab(before)
        val after = image.copy()
        ColorSpaces.linearToLab(after)

        val corner = before.index(4, before.height - 5)
        val deltaA = after.data[corner + 1] - before.data[corner + 1]
        val deltaB = after.data[corner + 2] - before.data[corner + 2]

        assertEquals(result.params.appliedDeltaA, deltaA, 0.05f, "background a* delta")
        assertEquals(result.params.appliedDeltaB, deltaB, 0.05f, "background b* delta")
    }

    @Test
    @DisplayName("Reduced-strength regrade moves the frame roughly half as far (§9.5)")
    fun reducedStrengthHalvesTheMove() {
        val full = gradedSkin(Triple(232, 160, 120), settings).second
        val half = gradedSkin(Triple(232, 160, 120), settings.scaled(0.5f)).second

        assertEquals(full.appliedDeltaB * 0.5f, half.appliedDeltaB, 0.05f)
        assertTrue(
            abs(half.finalSkinB - full.finalSkinB) > 0.5f,
            "reduced strength produced the same result as full strength",
        )
    }

    @Test
    @DisplayName("A portrait fixture routes to PORTRAIT and a document does not")
    fun routerAgreesWithFixtures() {
        val portrait = SyntheticFrames.toWorkingSpace(SyntheticFrames.portrait())
        assertEquals(ContentClass.PORTRAIT, FrameAnalyzer.analyze(portrait).route())

        val document = SyntheticFrames.toWorkingSpace(SyntheticFrames.document())
        val documentAnalysis = FrameAnalyzer.analyze(document)
        assertEquals(
            ContentClass.NON_PHOTOGRAPHIC,
            documentAnalysis.route(),
            "document scored edgeDensity=${documentAnalysis.edgeDensity} " +
                "meanChroma=${documentAnalysis.meanChroma}",
        )

        val scene = SyntheticFrames.toWorkingSpace(SyntheticFrames.wellExposedScene())
        assertEquals(ContentClass.SCENE, FrameAnalyzer.analyze(scene).route())
    }

    /** Issue #1: dim indoor portraits must not stack unbounded skin lift + exposure and blow highlights. */
    @Test
    @DisplayName("Dim indoor portrait bounds luminance move and avoids new highlight clipping (issue #1)")
    fun dimPortraitDoesNotStackAndClip() {
        val gamma = SyntheticFrames.portrait(
            skinRgb = Triple(132, 92, 74),
            backgroundRgb = Triple(38, 38, 40),
        )
        // Paint a bright window/highlight strip (~6% of frame, L* ~93) in the top rows.
        paintHorizontalBand(gamma, yStart = 0, yEnd = 38, value = 0.92f)

        val image = SyntheticFrames.toWorkingSpace(gamma)
        val before = FrameAnalyzer.analyze(image)
        val params = PortraitGrade.apply(image, before, settings).params
        val after = FrameAnalyzer.analyze(image)

        assertTrue(
            params.appliedDeltaL <= PortraitGrade.EXPOSURE_MAX_SHIFT + 0.01f,
            "skin L* lift ${params.appliedDeltaL} exceeded +/-${PortraitGrade.EXPOSURE_MAX_SHIFT} bound",
        )
        assertTrue(
            params.appliedDeltaL + params.exposureAmount <= PortraitGrade.EXPOSURE_MAX_SHIFT + 0.01f,
            "stacked L* lift (${params.appliedDeltaL} + ${params.exposureAmount}) exceeded budget",
        )
        val clipIncrease = after.clippedHighlightFraction - before.clippedHighlightFraction
        assertTrue(
            clipIncrease <= QualityGate.CLIPPING_INCREASE_MAX,
            "dim portrait introduced ${clipIncrease * 100f}% new highlight clipping",
        )
    }

    /** Issue #1 (mirror case) & #2: negative exposure on high-key frames must not crush shadows. */
    @Test
    @DisplayName("High-key portrait with dark shadows avoids shadow crush (issues #1, #2)")
    fun highKeyPortraitDoesNotCrushShadows() {
        val gamma = SyntheticFrames.portrait(
            skinRgb = Triple(222, 168, 140),
            backgroundRgb = Triple(232, 232, 234),
        )
        // Paint a dark shadow/hair strip (~6% of frame, L* ~6) in the bottom rows.
        paintHorizontalBand(gamma, yStart = gamma.height - 38, yEnd = gamma.height, value = 0.08f)

        val image = SyntheticFrames.toWorkingSpace(gamma)
        val before = FrameAnalyzer.analyze(image)
        PortraitGrade.apply(image, before, settings)
        val after = FrameAnalyzer.analyze(image)

        val crushIncrease = after.crushedShadowFraction - before.crushedShadowFraction
        assertTrue(
            crushIncrease <= QualityGate.SHADOW_INCREASE_MAX,
            "high-key portrait introduced ${crushIncrease * 100f}% new shadow crush",
        )
    }

    /**
     * Issue #2: exposure must use the post-shift median when the skin shift already
     * moved toward 50. Here appliedDeltaL (~+8) leaves ~+7 of shared budget, so the
     * shared ±15 limit is NOT reached; only the post-shift median (~48 -> +2) keeps
     * exposure well below the pre-grade median result (~+7..+10).
     */
    @Test
    @DisplayName("Exposure uses post-shift median even below the shared ±15 limit (issue #2)")
    fun exposureUsesPostShiftMedian() {
        val gamma = SyntheticFrames.portrait(
            skinRgb = Triple(164, 118, 96), // L* ~59 -> appliedDeltaL ~+9
            backgroundRgb = Triple(92, 92, 94), // L* ~39.4 -> pre ~+10.6, post ~+1.6
        )
        val image = SyntheticFrames.toWorkingSpace(gamma)
        val before = FrameAnalyzer.analyze(image)
        val params = PortraitGrade.apply(image, before, settings).params

        val remainingBudget = PortraitGrade.EXPOSURE_MAX_SHIFT - params.appliedDeltaL
        val preExpected = PortraitGrade.EXPOSURE_TARGET_L - before.medianL
        val postExpected = (preExpected - params.appliedDeltaL).coerceAtLeast(0f)
        assertTrue(
            remainingBudget > 4f,
            "test fixture must leave >4 L* of shared budget, got $remainingBudget (appliedDeltaL=${params.appliedDeltaL})",
        )
        assertTrue(
            params.exposureAmount < remainingBudget - 2f,
            "exposureAmount=${params.exposureAmount} hit shared limit ($remainingBudget) rather than post-shift median",
        )
        assertEquals(
            postExpected,
            params.exposureAmount,
            1.5f,
            "exposureAmount=${params.exposureAmount} did not match post-shift expectation ($postExpected) " +
                "(pre=$preExpected, appliedDeltaL=${params.appliedDeltaL})",
        )
    }

    /**
     * Issue #2 (opposite signs of pre and post): when the skin shift carries the frame
     * median across L* 50 (pre > 0, post < 0), exposure must be 0.
     */
    @Test
    @DisplayName("Exposure is zero when skin shift crosses target median 50 (issue #2)")
    fun exposureIsZeroWhenSkinShiftCrossesTargetMedian() {
        val gamma = SyntheticFrames.portrait(
            skinRgb = Triple(176, 128, 104), // L* ~57 -> appliedDeltaL ~+11
            backgroundRgb = Triple(106, 106, 108), // L* ~45 -> pre ~+5, post ~-6
        )
        val image = SyntheticFrames.toWorkingSpace(gamma)
        val before = FrameAnalyzer.analyze(image)
        assertTrue(before.medianL < PortraitGrade.EXPOSURE_TARGET_L, "pre-grade median must be < 50")

        val params = PortraitGrade.apply(image, before, settings).params
        assertEquals(
            0f,
            params.exposureAmount,
            0.01f,
            "exposure must be 0 when skin shift (+${params.appliedDeltaL}) crosses median 50 from ${before.medianL}",
        )
    }

    /**
     * Opposite-direction skin shift and exposure: when skin is slightly bright (appliedDeltaL < 0)
     * on a dark background (pre > 0, post > pre), exposure uses the pre-shift distance to 50
     * so it does not grow to compensate for the skin shift.
     */
    @Test
    @DisplayName("Opposite-direction skin shift and exposure use the smaller pre-shift bound")
    fun oppositeDirectionSkinShiftAndExposureUsePreShiftBound() {
        val gamma = SyntheticFrames.portrait(
            skinRgb = Triple(234, 182, 156), // L* ~75 -> appliedDeltaL ~-7
            backgroundRgb = Triple(88, 88, 90), // L* ~38 -> pre ~+12, post ~+19
        )
        val image = SyntheticFrames.toWorkingSpace(gamma)
        val before = FrameAnalyzer.analyze(image)
        val preExpected = PortraitGrade.EXPOSURE_TARGET_L - before.medianL
        val params = PortraitGrade.apply(image, before, settings).params

        assertTrue(params.appliedDeltaL < -3f, "expected negative skin L* shift, got ${params.appliedDeltaL}")
        assertTrue(preExpected in 8f..13.5f, "expected pre-shift distance in [8, 13.5], got $preExpected")
        assertEquals(
            preExpected,
            params.exposureAmount,
            0.5f,
            "opposite-direction exposure should match pre-shift distance ($preExpected), not inflated post-shift",
        )
    }

    /**
     * Issue #3 (highlight): highlight roll-off shoulder must asymptote inside L* 98.
     * Uses a ~6 L* shift (< 10 L*) where the old 100 ceiling measurably clips a ~96.4 L* patch.
     */
    @Test
    @DisplayName("Portrait highlight roll-off shoulder stays inside L* 98 clip bound (issue #3)")
    fun highlightShoulderStaysInsideClipBound() {
        val brightGamma = SyntheticFrames.portrait(
            skinRgb = Triple(172, 124, 100), // L* ~60 after shading -> ~+8 L* lift (< 10 L*)
            backgroundRgb = Triple(115, 115, 115), // L* ~48.5 -> small non-negative exposure
        )
        paintHorizontalBand(brightGamma, yStart = 0, yEnd = 38, value = 0.965f)
        val brightImage = SyntheticFrames.toWorkingSpace(brightGamma)
        val brightBefore = FrameAnalyzer.analyze(brightImage)
        val params = PortraitGrade.apply(brightImage, brightBefore, settings).params
        assertTrue(
            params.appliedDeltaL in 2f..10f,
            "fixture must produce a positive skin L* lift in 2..10, got ${params.appliedDeltaL}",
        )
        val brightAfter = FrameAnalyzer.analyze(brightImage)
        val clipIncrease = brightAfter.clippedHighlightFraction - brightBefore.clippedHighlightFraction
        assertTrue(
            clipIncrease <= 0.0001f,
            "highlight shoulder placed ${clipIncrease * 100f}% pixels above L* ${FrameAnalyzer.CLIPPED_HIGHLIGHT_L}",
        )
    }

    /**
     * Issue #3 (shadow): shadow roll-off toe must asymptote inside L* 2.
     * Uses a ~-6 L* shift where the old 0 floor measurably crushes a ~3.6 L* patch.
     */
    @Test
    @DisplayName("Portrait shadow roll-off toe stays inside L* 2 crush bound (issue #3)")
    fun shadowShoulderStaysInsideCrushBound() {
        val darkGamma = SyntheticFrames.portrait(
            skinRgb = Triple(230, 178, 152),
            backgroundRgb = Triple(124, 124, 124),
        )
        paintHorizontalBand(darkGamma, yStart = darkGamma.height - 38, yEnd = darkGamma.height, value = 0.048f)
        val darkImage = SyntheticFrames.toWorkingSpace(darkGamma)
        val darkBefore = FrameAnalyzer.analyze(darkImage)
        PortraitGrade.apply(darkImage, darkBefore, settings)
        val darkAfter = FrameAnalyzer.analyze(darkImage)
        val crushIncrease = darkAfter.crushedShadowFraction - darkBefore.crushedShadowFraction
        assertTrue(
            crushIncrease <= 0.0001f,
            "shadow shoulder placed ${crushIncrease * 100f}% pixels below L* ${FrameAnalyzer.CRUSHED_SHADOW_L}",
        )
    }

    /** Monotonicity, continuity across 2.5 / 97.5 (no step), direction preservation, and continuity at band = 0.01. */
    @Test
    @DisplayName("Roll-off is monotonic and continuous across 2.5, 97.5, and band = 0.01")
    fun rolloffIsMonotonicAndContinuousAcrossSmallBand() {
        val coarseLs = (0..1000).map { it * 0.1f }
        val fineShadowLs = (0..40).map { 2.30f + it * 0.01f } // 2.30..2.70 in 0.01 steps
        val fineHighlightLs = (0..40).map { 97.30f + it * 0.01f } // 97.30..97.70 in 0.01 steps
        val allSampleLs = (coarseLs + fineShadowLs + fineHighlightLs).sorted()

        for (delta in listOf(-15f, -6f, -2f, -0.011f, -0.009f, 0.009f, 0.011f, 2f, 6f, 15f)) {
            val band = abs(delta).coerceAtMost(PortraitGrade.MAX_ROLLOFF_BAND_L)
            val liftingUp = delta > 0f
            var prev = Float.NEGATIVE_INFINITY
            for (l in allSampleLs) {
                val out = PortraitGrade.rolloffL(l, delta, band, liftingUp)
                assertTrue(
                    out >= prev - 1e-5f,
                    "rolloffL non-monotonic for delta=$delta at l=$l: out=$out < prev=$prev",
                )
                if (liftingUp) {
                    assertTrue(out >= l - 1e-5f, "lift darkened pixel l=$l to $out for delta=$delta")
                } else {
                    assertTrue(out <= l + 1e-5f, "darkening brightened pixel l=$l to $out for delta=$delta")
                }
                prev = out
            }

            // Neighbouring 0.01-step samples across 2.5 and 97.5 must not jump (no step at bounds).
            for (fineGrid in listOf(fineShadowLs, fineHighlightLs)) {
                for (idx in 1 until fineGrid.size) {
                    val l0 = fineGrid[idx - 1]
                    val l1 = fineGrid[idx]
                    val y0 = PortraitGrade.rolloffL(l0, delta, band, liftingUp)
                    val y1 = PortraitGrade.rolloffL(l1, delta, band, liftingUp)
                    assertTrue(
                        y1 - y0 <= 0.05f,
                        "step jump for delta=$delta across [$l0, $l1]: $y0 -> $y1 (jump=${y1 - y0})",
                    )
                }
            }

            if (liftingUp) {
                assertEquals(97.5f, PortraitGrade.rolloffL(97.5f, delta, band, true), 1e-5f)
                assertEquals(100f, PortraitGrade.rolloffL(100f, delta, band, true), 1e-5f)
            } else {
                assertEquals(2.5f, PortraitGrade.rolloffL(2.5f, delta, band, false), 1e-5f)
                assertEquals(0f, PortraitGrade.rolloffL(0f, delta, band, false), 1e-5f)
            }
        }

        // Continuity across band = 0.01: no sudden step for any luminance in [0, 100].
        for (l in allSampleLs) {
            val belowUp = PortraitGrade.rolloffL(l, 0.009f, 0.009f, true)
            val aboveUp = PortraitGrade.rolloffL(l, 0.011f, 0.011f, true)
            assertTrue(
                abs(aboveUp - belowUp) < 0.02f,
                "discontinuity across band=0.01 (up) at l=$l: $belowUp -> $aboveUp",
            )
            val belowDown = PortraitGrade.rolloffL(l, -0.009f, 0.009f, false)
            val aboveDown = PortraitGrade.rolloffL(l, -0.011f, 0.011f, false)
            assertTrue(
                abs(aboveDown - belowDown) < 0.02f,
                "discontinuity across band=0.01 (down) at l=$l: $belowDown -> $aboveDown",
            )
        }
    }

    private fun paintHorizontalBand(image: FloatImage, yStart: Int, yEnd: Int, value: Float) {
        for (y in yStart until yEnd) {
            for (x in 0 until image.width) {
                val i = image.index(x, y)
                image.data[i] = value
                image.data[i + 1] = value
                image.data[i + 2] = value
            }
        }
    }
}

private fun dev.sift.model.DerivedParams.PortraitParams.finalSkinLabString() =
    "L*%.2f a*%.2f b*%.2f".format(finalSkinL, finalSkinA, finalSkinB)
