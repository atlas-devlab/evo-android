// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

final class LyricTimeline {
    private static final Pattern ACCENTS = Pattern.compile("\\p{M}+");

    private LyricTimeline() { }

    static String searchKey(String text) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFD);
        return ACCENTS.matcher(normalized).replaceAll("").toLowerCase(Locale.ROOT).trim();
    }

    static long effectiveTime(long lineMs, long offsetMs) {
        if (offsetMs > 0 && lineMs > Long.MAX_VALUE - offsetMs) {
            return Long.MAX_VALUE;
        }
        return Math.max(0, lineMs + offsetMs);
    }

    static int activeLine(List<MusicImport.LyricLine> lines, long positionMs, long offsetMs) {
        int first = 0;
        int end = lines.size();
        while (first < end) {
            int middle = (first + end) >>> 1;
            if (effectiveTime(lines.get(middle).timeMs(), offsetMs) <= positionMs) {
                first = middle + 1;
            } else {
                end = middle;
            }
        }
        return first - 1;
    }
}
