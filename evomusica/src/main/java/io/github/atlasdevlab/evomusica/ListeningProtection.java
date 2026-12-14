// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;

import java.util.List;
import java.util.function.IntToDoubleFunction;

final class ListeningProtection {
    static final float MAX_GAIN = 0.5f;
    private static final double TARGET_ATTENUATION_DB = 12.0;
    private static final int UNKNOWN_TYPE = AudioDeviceInfo.TYPE_UNKNOWN;
    enum Output { SPEAKER, WIRED, BLUETOOTH, USB, UNKNOWN }

    record Profile(Output output, boolean routeReported, int deviceType, int limit, boolean curveUsed) {}

    record CurveLimit(int index, boolean valid) {}

    private record Route(int deviceType, boolean reported) {}

    private static class MediaAttributes {
        private static final AudioAttributes MUSIC = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
    }

    private ListeningProtection() {}

    static Profile resolve(AudioManager manager, int min, int max) {
        return resolve(manager, min, max, null);
    }

    static Profile resolve(AudioManager manager, int min, int max, AudioDeviceInfo routed) {
        Route route = route(manager, routed);
        Output output = classify(route.deviceType());
        int baseLimit = stepCeiling(output, min, max);
        if (baseLimit < 0 || !route.reported() || route.deviceType() == UNKNOWN_TYPE) {
            return new Profile(output, route.reported(), route.deviceType(), baseLimit, false);
        }

        CurveLimit curve = curveLimit(min, max, baseLimit,
                index -> volumeDb(manager, route.deviceType(), index));
        return new Profile(output, true, route.deviceType(), curve.index(), curve.valid());
    }

    private static Route route(AudioManager manager, AudioDeviceInfo routed) {
        if (routed != null) return new Route(routed.getType(), true);
        if (manager == null) return new Route(UNKNOWN_TYPE, false);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                List<AudioDeviceInfo> selected = manager.getAudioDevicesForAttributes(MediaAttributes.MUSIC);
                if (selected.size() == 1) return new Route(selected.get(0).getType(), true);
                if (selected.size() > 1) return new Route(UNKNOWN_TYPE, false);
            }

            int nearby = UNKNOWN_TYPE;
            for (AudioDeviceInfo device : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                int type = device.getType();
                if (type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) {
                    if (nearby != UNKNOWN_TYPE && nearby != type) {
                        return new Route(UNKNOWN_TYPE, false);
                    }
                    nearby = type;
                    if (nearby == UNKNOWN_TYPE) return new Route(UNKNOWN_TYPE, false);
                }
            }
            if (nearby != UNKNOWN_TYPE) return new Route(nearby, false);
        } catch (RuntimeException unavailable) {
            // Routing queries are optional, particularly on modified Android distributions.
        }
        return new Route(UNKNOWN_TYPE, false);
    }

    private static Output classify(int type) {
        return switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> Output.SPEAKER;
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> Output.WIRED;
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                 AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
                 AudioDeviceInfo.TYPE_BLE_BROADCAST, AudioDeviceInfo.TYPE_HEARING_AID -> Output.BLUETOOTH;
            case AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY,
                 AudioDeviceInfo.TYPE_USB_HEADSET -> Output.USB;
            default -> Output.UNKNOWN;
        };
    }

    static int stepCeiling(Output output, int min, int max) {
        if (min < 0 || max <= min) return -1;
        int percent = output == Output.SPEAKER ? 50 : 40;
        return min + (int) (((long) max - min) * percent / 100);
    }

    static CurveLimit curveLimit(int min, int max, int baseLimit, IntToDoubleFunction gainAt) {
        CurveLimit fallback = new CurveLimit(baseLimit, false);
        int firstAudible = Math.max(1, min);
        if (baseLimit < firstAudible || max <= baseLimit) return fallback;

        double maximum = gainAt.applyAsDouble(max);
        double capped = gainAt.applyAsDouble(baseLimit);
        double quiet = gainAt.applyAsDouble(firstAudible);
        if (!plausible(maximum) || !plausible(capped) || !plausibleOrMute(quiet)
                || quiet > capped || capped > maximum || maximum - quiet < 1.0) {
            return fallback;
        }
        double target = maximum - TARGET_ATTENUATION_DB;
        if (capped <= target) return new CurveLimit(baseLimit, true);
        if (quiet > target) return fallback;

        int low = firstAudible;
        int high = baseLimit;
        double quietBound = quiet;
        double loudBound = capped;
        while (high - low > 1) {
            int middle = low + (high - low) / 2;
            double gain = gainAt.applyAsDouble(middle);
            if (!plausibleOrMute(gain) || gain < quietBound || gain > loudBound) return fallback;
            if (gain <= target) {
                low = middle;
                quietBound = gain;
            } else {
                high = middle;
                loudBound = gain;
            }
        }
        return plausible(quietBound) ? new CurveLimit(low, true) : fallback;
    }

    static float readAttenuation(AudioManager manager, Profile profile, int index) {
        if (manager == null || profile == null || !profile.curveUsed() || index < 0) return Float.NaN;
        try {
            if (manager.isStreamMute(AudioManager.STREAM_MUSIC)) return Float.NaN;
            int max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            double maximum = volumeDb(manager, profile.deviceType(), max);
            double current = volumeDb(manager, profile.deviceType(), index);
            if (plausible(current) && plausible(maximum) && current <= maximum) {
                return (float) (current - maximum);
            }
        } catch (RuntimeException unavailable) {
            // Relative attenuation can disappear while Android changes routes.
        }
        return Float.NaN;
    }

    private static boolean plausible(double value) {
        return Double.isFinite(value) && value >= -120.0 && value <= 24.0;
    }

    private static boolean plausibleOrMute(double value) {
        return value == Double.NEGATIVE_INFINITY || plausible(value);
    }

    private static double volumeDb(AudioManager manager, int deviceType, int index) {
        try {
            return manager.getStreamVolumeDb(AudioManager.STREAM_MUSIC, index, deviceType);
        } catch (RuntimeException unavailable) {
            return Double.NaN;
        }
    }
}
