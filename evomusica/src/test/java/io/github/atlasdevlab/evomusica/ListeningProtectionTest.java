// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ListeningProtectionTest {
    @Test
    public void stepCapHandlesXiaomiFineStepsAndStandardAndroidRanges() {
        assertEquals(75, ListeningProtection.stepCeiling(ListeningProtection.Output.SPEAKER, 0, 150));
        assertEquals(60, ListeningProtection.stepCeiling(ListeningProtection.Output.BLUETOOTH, 0, 150));
        assertEquals(6, ListeningProtection.stepCeiling(ListeningProtection.Output.WIRED, 0, 15));
        assertEquals(8, ListeningProtection.stepCeiling(ListeningProtection.Output.USB, 4, 15));
        assertEquals(6, ListeningProtection.stepCeiling(ListeningProtection.Output.UNKNOWN, 0, 15));
        assertEquals(-1, ListeningProtection.stepCeiling(ListeningProtection.Output.UNKNOWN, 5, 5));
    }

    @Test
    public void selectsLoudestPermittedStepWhenCurveNeedsMoreAttenuation() {
        var result = ListeningProtection.curveLimit(0, 15, 7, index -> -(15.0 - index));
        assertEquals(3, result.index());
        assertTrue(result.valid());
    }

    @Test
    public void keepsPercentageLimitWhenCurveAlreadyMeetsTarget() {
        var result = ListeningProtection.curveLimit(0, 15, 6, index -> -3.0 * (15 - index));
        assertEquals(6, result.index());
        assertTrue(result.valid());
    }

    @Test
    public void fallsBackForMissingFlatOrImplausibleCurves() {
        var missing = ListeningProtection.curveLimit(0, 150, 60, index -> Double.NaN);
        var flat = ListeningProtection.curveLimit(0, 150, 60, index -> 0.0);
        var reversed = ListeningProtection.curveLimit(0, 150, 60, index -> -index);
        var sentinel = ListeningProtection.curveLimit(0, 150, 60, index -> index <= 15 ? -20.0 : -758.0);
        for (var result : new ListeningProtection.CurveLimit[]{missing, flat, reversed, sentinel}) {
            assertEquals(60, result.index());
            assertFalse(result.valid());
        }
    }

    @Test
    public void fallsBackWhenOnlyMuteCouldMeetTarget() {
        var result = ListeningProtection.curveLimit(0, 15, 6, index -> (index - 15) / 3.0);
        assertEquals(6, result.index());
        assertFalse(result.valid());
    }
}
