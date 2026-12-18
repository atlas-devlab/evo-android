// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import android.media.audiofx.AudioEffect;
import android.media.audiofx.Equalizer;
import android.util.Log;

enum ListeningProfile {
    NATURAL(),
    VOICE(-650, -600, -450, -200, 0, 0, -100, -350, -550),
    SOUNDTRACK(-150, 0, -100, -350, -400, -200, -50, 0, -200),
    SPORT(-450, 0, -100, -350, -300, -100, 0, -250, -550);

    private static final String TAG = "EvoMusicaEqualizer";
    private static final int LOWEST_ANCHOR_MILLIHZ = 60_000;
    private static final double LOG_TWO = Math.log(2);
    // Each successive anchor doubles in frequency. All levels are in millibels.
    private final int[] levels;

    ListeningProfile(int... levels) {
        this.levels = levels;
    }

    static ListeningProfile parse(String name) {
        if (name == null) return null;
        try {
            return valueOf(name);
        } catch (IllegalArgumentException unknown) {
            return null;
        }
    }

    int levelAt(int frequencyMilliHz) {
        if (this == NATURAL) return 0;
        if (frequencyMilliHz <= LOWEST_ANCHOR_MILLIHZ) return levels[0];
        double octave = Math.log((double) frequencyMilliHz / LOWEST_ANCHOR_MILLIHZ) / LOG_TWO;
        int lower = (int) octave;
        if (lower >= levels.length - 1) return levels[levels.length - 1];
        return (int) Math.round(levels[lower] + (levels[lower + 1] - levels[lower]) * (octave - lower));
    }

    static final class EqualizerSession {
        private Equalizer equalizer;
        private Equalizer.Settings previousSettings;
        private boolean previouslyEnabled;

        void bind(ListeningProfile profile, int audioSessionId) {
            release();
            if (profile == NATURAL || audioSessionId <= 0) return;
            try {
                equalizer = new Equalizer(0, audioSessionId);
                if (!equalizer.hasControl() || !applyCutOnly(profile)) release();
            } catch (RuntimeException unavailable) {
                Log.d(TAG, "Equalizer unavailable for the current audio session", unavailable);
                release();
            }
        }

        private boolean applyCutOnly(ListeningProfile profile) {
            short count = equalizer.getNumberOfBands();
            short[] range = equalizer.getBandLevelRange();
            if (count <= 0 || range[0] >= 0 || range[0] > range[1]) return false;
            short[] applied = new short[count];
            boolean hasCut = false;
            for (short band = 0; band < count; band++) {
                int frequencyMilliHz = equalizer.getCenterFreq(band);
                if (frequencyMilliHz <= 0) return false;
                int level = profile.levelAt(frequencyMilliHz);
                applied[band] = (short) Math.max(range[0], Math.min(Math.min(range[1], 0), level));
                hasCut |= applied[band] < 0;
            }
            if (!hasCut) return false;

            previouslyEnabled = equalizer.getEnabled();
            previousSettings = equalizer.getProperties();
            if (previousSettings == null) return false;
            for (short band = 0; band < count; band++) {
                equalizer.setBandLevel(band, applied[band]);
            }
            return equalizer.setEnabled(true) == AudioEffect.SUCCESS;
        }

        boolean isActive() {
            try {
                return equalizer != null && equalizer.hasControl() && equalizer.getEnabled();
            } catch (RuntimeException unavailable) {
                return false;
            }
        }

        void release() {
            Equalizer old = equalizer;
            Equalizer.Settings settings = previousSettings;
            equalizer = null;
            previousSettings = null;
            if (old == null) return;
            try {
                if (settings != null && old.hasControl()) {
                    if (!previouslyEnabled) old.setEnabled(false);
                    old.setProperties(settings);
                    if (previouslyEnabled) old.setEnabled(true);
                }
            } catch (RuntimeException unavailable) {
                Log.d(TAG, "Could not restore the previous equalizer state", unavailable);
            } finally {
                try {
                    old.release();
                } catch (RuntimeException unavailable) {
                    Log.d(TAG, "Could not release the equalizer", unavailable);
                }
            }
        }
    }
}
