// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class ListeningProfileTest {
    @Test
    public void profilesKeepEveryFrequencyAtOrBelowUnity() {
        for (ListeningProfile profile : ListeningProfile.values()) {
            for (int frequency = 20_000; frequency <= 20_000_000; frequency *= 2) {
                assertTrue(profile.levelAt(frequency) <= 0);
                if (profile == ListeningProfile.NATURAL) assertEquals(0, profile.levelAt(frequency));
            }
        }
    }

    @Test
    public void profilesKeepTheirOwnFrequencyEmphasis() {
        int bass = 120_000;
        int mids = 960_000;
        int highs = 7_680_000;
        assertTrue(ListeningProfile.VOICE.levelAt(bass) < ListeningProfile.VOICE.levelAt(mids));
        assertTrue(ListeningProfile.SOUNDTRACK.levelAt(mids) < ListeningProfile.SOUNDTRACK.levelAt(highs));
        assertTrue(ListeningProfile.SPORT.levelAt(highs) < ListeningProfile.SPORT.levelAt(bass));
    }

    @Test
    public void profileNamesRoundTripAndUnknownNamesAreRejected() {
        for (ListeningProfile profile : ListeningProfile.values()) {
            assertEquals(profile, ListeningProfile.parse(profile.name()));
        }
        assertNull(ListeningProfile.parse(null));
        assertNull(ListeningProfile.parse("unknown"));
    }
}
