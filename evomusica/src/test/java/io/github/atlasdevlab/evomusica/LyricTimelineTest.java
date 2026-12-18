// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class LyricTimelineTest {
    private final List<MusicImport.LyricLine> lines = Arrays.asList(
            new MusicImport.LyricLine(300, "Primo"),
            new MusicImport.LyricLine(800, "Secondo"),
            new MusicImport.LyricLine(2000, ""));

    @Test public void searchIgnoresCaseAccentsAndSurroundingSpace() {
        assertEquals("e gia cosi", LyricTimeline.searchKey(" È GIÀ COSÌ "));
        assertEquals("citta", LyricTimeline.searchKey("citta\u0300"));
    }

    @Test public void positiveOffsetDelaysHighlightAndSeekTogether() {
        long cue = LyricTimeline.effectiveTime(lines.get(1).timeMs(), 500);
        assertEquals(1300L, cue);
        assertEquals(0, LyricTimeline.activeLine(lines, cue - 1, 500));
        assertEquals(1, LyricTimeline.activeLine(lines, cue, 500));
        assertEquals(-1, LyricTimeline.activeLine(lines, 799, 500));
    }

    @Test public void negativeOffsetClampsEarlyCuesAndKeepsLatestLine() {
        assertEquals(0L, LyricTimeline.effectiveTime(lines.get(0).timeMs(), -1000));
        assertEquals(0L, LyricTimeline.effectiveTime(lines.get(1).timeMs(), -1000));
        assertEquals(1, LyricTimeline.activeLine(lines, 0, -1000));
        assertEquals(2, LyricTimeline.activeLine(lines, 1000, -1000));
    }
}
