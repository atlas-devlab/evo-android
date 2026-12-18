// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.audiofx.AudioEffect;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.ForwardingPlayer;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.PlayerMessage;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionCommands;
import androidx.media3.session.SessionError;
import androidx.media3.session.SessionResult;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@UnstableApi
public final class PlaybackService extends MediaSessionService {
    public static final String CMD_SET_A = "evomusica.set_a";
    public static final String CMD_SET_B = "evomusica.set_b";
    public static final String CMD_CLEAR_LOOP = "evomusica.clear_loop";
    public static final String CMD_GET_STATUS = "evomusica.status";
    public static final String CMD_WORKOUT = "evomusica.workout";
    public static final String CMD_SET_LISTENING_PROFILE = "evomusica.set_listening_profile";
    public static final String CMD_SET_PROTECTION = "evomusica.set_protection";
    public static final String PROFILE_NAME = "profile_name";
    public static final String PROTECTION_ENABLED = "protection_enabled";
    public static final String WORKOUT_MINUTES = "workout_minutes";
    public static final String STATUS_A_MS = "a_ms";
    public static final String STATUS_B_MS = "b_ms";
    public static final String STATUS_WORKOUT_REMAINING_MS = "workout_remaining_ms";
    public static final String STATUS_WEEK_LISTEN_MS = "week_listen_ms";
    public static final String STATUS_AUDIO_SESSION_ID = "audio_session_id";
    public static final String STATUS_GAIN_PERCENT = "gain_percent";
    public static final String STATUS_VOLUME_LIMIT_STEP = "volume_limit_step";
    public static final String STATUS_VOLUME_MAX_STEP = "volume_max_step";
    public static final String STATUS_VOLUME_CURRENT_STEP = "volume_current_step";
    public static final String STATUS_OUTPUT_TYPE = "output_type";
    public static final String STATUS_OUTPUT_REPORTED = "output_reported";
    public static final String STATUS_ANDROID_ATTENUATION_DB = "android_attenuation_db";
    public static final String STATUS_VOLUME_CURVE_USED = "volume_curve_used";
    public static final String STATUS_VOLUME_LIMIT_ACTIVE = "volume_limit_active";
    public static final String STATUS_VOLUME_ADJUSTMENT_UNAVAILABLE = "volume_adjustment_unavailable";
    public static final String STATUS_LISTENING_PROFILE = "listening_profile";
    public static final String STATUS_LISTENING_PROFILE_ACTIVE = "listening_profile_active";
    public static final String STATUS_PROTECTION_ENABLED = "protection_enabled";

    private static final String TAG = "EvoMusicaService";
    private static final long CHECKPOINT_INTERVAL_MS = 15_000;
    private static final long VOLUME_CHECK_INTERVAL_MS = 225;
    private static final long PROFILE_REFRESH_INTERVAL_MS = 1_000;
    private static final long MIN_LOOP_MS = 750;
    private static final long MIN_DISTANCE_FROM_END_MS = 300;
    private static final long QUICK_SKIP_MS = 15_000;
    private static final String[] APP_COMMANDS = {CMD_SET_A, CMD_SET_B, CMD_CLEAR_LOOP, CMD_GET_STATUS,
            CMD_WORKOUT, CMD_SET_LISTENING_PROFILE, CMD_SET_PROTECTION};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService disk = Executors.newSingleThreadExecutor();
    private final Runnable tick = this::onTick;
    private final Set<String> failedTracks = new HashSet<>();
    private final AudioDeviceCallback deviceCallback = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
            onAudioDevicesChanged();
        }

        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
            onAudioDevicesChanged();
        }
    };
    private ExoPlayer player;
    private MediaSession session;
    private AudioManager audioManager;
    private SharedPreferences audioPreferences;
    private MusicStore store;
    private PlaybackQueue savedQueue;
    private boolean destroyed;
    private boolean restoringQueue;
    private List<MediaItem> previousQueue = Collections.emptyList();
    private String queueRevision;
    private long nextCheckpoint;
    private long scheduledTickAt = -1;

    private long loopA = -1;
    private long loopB = -1;
    private int loopIndex = C.INDEX_UNSET;
    private PlayerMessage loopMessage;
    private long nextVolumeCheck;
    private long nextProfileRefresh;
    private long workoutEndsAt = -1;
    private volatile AudioTrack outputTrack;
    private ListeningProtection.Profile protectionProfile;
    private boolean volumeFixed = true;
    private boolean volumeAdjustmentFailed;
    private int maxVolume = -1;
    private int currentVolume = -1;
    private int effectSessionId;
    private int equalizerOutputId;
    private boolean protectionEnabled = true;
    private ListeningProfile listeningProfile = ListeningProfile.NATURAL;
    private final ListeningProfile.EqualizerSession equalizer = new ListeningProfile.EqualizerSession();

    private String listeningUri;
    private boolean skippingUnavailable;
    private long startedListeningAt = -1;
    private long pendingListenMs;
    private long itemListenMs;
    private long savedWeekListenMs;
    private long uncommittedListenMs;
    private long nextWeekRefresh;

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = getSystemService(AudioManager.class);
        audioPreferences = getSharedPreferences("audio_preferences", MODE_PRIVATE);
        protectionEnabled = audioPreferences.getBoolean(PROTECTION_ENABLED, true);
        ListeningProfile savedProfile = ListeningProfile.parse(audioPreferences.getString(PROFILE_NAME, null));
        if (savedProfile != null) listeningProfile = savedProfile;
        store = new MusicStore(getApplicationContext());
        savedQueue = new PlaybackQueue(getApplicationContext());
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(this) {
            @Override
            protected AudioSink buildAudioSink(Context context, boolean enableFloatOutput,
                    boolean enableAudioTrackPlaybackParams) {
                return new DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                        .setAudioTrackProvider((config, attributes, sessionId, trackContext) -> {
                            AudioTrack track = DefaultAudioSink.AudioTrackProvider.DEFAULT
                                    .getAudioTrack(config, attributes, sessionId, trackContext);
                            outputTrack = track;
                            return track;
                        })
                        .build();
            }
        }
                .setEnableDecoderFallback(true)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);
        player = new ExoPlayer.Builder(this, renderers)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(), true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .build();
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                .build());
        player.setVolume(volumeCeiling());
        player.addListener(new PlaybackListener());

        MediaSession.Builder builder = new MediaSession.Builder(this, new LimitedPlayer(player))
                .setCallback(new SessionCallbacks());
        Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (launch != null) {
            builder.setSessionActivity(PendingIntent.getActivity(this, 0, launch,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        }
        session = builder.build();
        checkVolumeImmediately(false);
        if (audioManager != null) audioManager.registerAudioDeviceCallback(deviceCallback, handler);
        refreshWeekIfDue(SystemClock.elapsedRealtime());
        disk.execute(() -> {
            PlaybackQueue.Saved saved = savedQueue.read();
            if (saved != null) handler.post(() -> restoreQueue(saved));
        });
    }

    @Override
    @Nullable
    public MediaSession onGetSession(@NonNull MediaSession.ControllerInfo controllerInfo) {
        return session;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        handler.removeCallbacks(tick);
        if (audioManager != null) audioManager.unregisterAudioDeviceCallback(deviceCallback);
        clearLoop();
        flushListen(SystemClock.elapsedRealtime(), false);
        startedListeningAt = -1;
        saveCheckpoint();
        updateEffectSession(0);
        session.release();
        player.release();
        outputTrack = null;
        disk.shutdown();
        super.onDestroy();
    }

    private final class SessionCallbacks implements MediaSession.Callback {
        @Override
        @NonNull
        @SuppressWarnings("deprecation")
        public MediaSession.ConnectionResult onConnect(@NonNull MediaSession mediaSession,
                @NonNull MediaSession.ControllerInfo controller) {
            boolean ownApp = controller.getUid() == Process.myUid();
            if (!ownApp && !controller.isTrusted() && !mediaSession.isMediaNotificationController(controller)) {
                return MediaSession.ConnectionResult.reject();
            }
            Player.Commands.Builder playerCommands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
                    .buildUpon()
                    .remove(Player.COMMAND_SET_VOLUME)
                    .remove(Player.COMMAND_SET_DEVICE_VOLUME)
                    .remove(Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS)
                    .remove(Player.COMMAND_ADJUST_DEVICE_VOLUME)
                    .remove(Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS);
            SessionCommands.Builder sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon();
            if (ownApp) {
                for (String action : APP_COMMANDS) {
                    sessionCommands.add(new SessionCommand(action, Bundle.EMPTY));
                }
            } else {
                playerCommands.remove(Player.COMMAND_SET_MEDIA_ITEM).remove(Player.COMMAND_CHANGE_MEDIA_ITEMS);
            }
            return new MediaSession.ConnectionResult.AcceptedResultBuilder(mediaSession)
                    .setAvailablePlayerCommands(playerCommands.build())
                    .setAvailableSessionCommands(sessionCommands.build())
                    .build();
        }

        @Override
        @NonNull
        public ListenableFuture<List<MediaItem>> onAddMediaItems(@NonNull MediaSession mediaSession,
                @NonNull MediaSession.ControllerInfo controller, @NonNull List<MediaItem> mediaItems) {
            if (controller.getUid() != Process.myUid()) {
                return Futures.immediateFailedFuture(new SecurityException("Queue changes are local to the app"));
            }
            List<MediaItem> resolved = new ArrayList<>(mediaItems.size());
            for (MediaItem item : mediaItems) {
                Uri uri = item.localConfiguration != null ? item.localConfiguration.uri : Uri.parse(item.mediaId);
                if (!"content".equals(uri.getScheme())) {
                    return Futures.immediateFailedFuture(new IllegalArgumentException("Select a local audio file"));
                }
                resolved.add(item.buildUpon().setUri(uri).setMediaId(uri.toString()).build());
            }
            return Futures.immediateFuture(resolved);
        }

        @Override
        @NonNull
        public ListenableFuture<SessionResult> onCustomCommand(@NonNull MediaSession mediaSession,
                @NonNull MediaSession.ControllerInfo controller, @NonNull SessionCommand command,
                @NonNull Bundle arguments) {
            if (controller.getUid() != Process.myUid()) {
                return Futures.immediateFuture(new SessionResult(SessionError.ERROR_PERMISSION_DENIED));
            }
            int result = switch (command.customAction) {
                case CMD_SET_A -> setLoopA();
                case CMD_SET_B -> setLoopB();
                case CMD_CLEAR_LOOP -> {
                    clearLoop();
                    yield SessionResult.RESULT_SUCCESS;
                }
                case CMD_GET_STATUS -> SessionResult.RESULT_SUCCESS;
                case CMD_WORKOUT -> changeWorkout(arguments.getInt(WORKOUT_MINUTES, -1));
                case CMD_SET_LISTENING_PROFILE -> changeListeningProfile(arguments.getString(PROFILE_NAME));
                case CMD_SET_PROTECTION -> changeProtection(arguments);
                default -> SessionResult.RESULT_ERROR_NOT_SUPPORTED;
            };
            return Futures.immediateFuture(new SessionResult(result, makeStatus()));
        }
    }

    private float volumeCeiling() {
        return protectionEnabled ? ListeningProtection.MAX_GAIN : 1f;
    }

    @SuppressWarnings("deprecation") // Bundle.get distinguishes a missing/wrong type from false.
    private int changeProtection(Bundle arguments) {
        if (!(arguments.get(PROTECTION_ENABLED) instanceof Boolean enabled)) {
            return SessionResult.RESULT_ERROR_BAD_VALUE;
        }
        if (protectionEnabled == enabled) return SessionResult.RESULT_SUCCESS;
        // Pause even when playback is buffering or temporarily suppressed.
        if (!enabled && player.getPlayWhenReady()) player.pause();
        protectionEnabled = enabled;
        audioPreferences.edit().putBoolean(PROTECTION_ENABLED, enabled).apply();
        player.setVolume(volumeCeiling());
        checkVolumeImmediately(enabled && hasPlaybackIntent());
        return SessionResult.RESULT_SUCCESS;
    }

    private int changeListeningProfile(String name) {
        ListeningProfile next = ListeningProfile.parse(name);
        if (next == null) return SessionResult.RESULT_ERROR_BAD_VALUE;
        boolean changed = listeningProfile != next;
        listeningProfile = next;
        if (changed) audioPreferences.edit().putString(PROFILE_NAME, next.name()).apply();
        if (changed || (next != ListeningProfile.NATURAL && !equalizer.isActive())) {
            bindEqualizer(currentOutputRoute());
        }
        return SessionResult.RESULT_SUCCESS;
    }

    private final class LimitedPlayer extends ForwardingPlayer {
        LimitedPlayer(ExoPlayer player) {
            super(player);
        }

        @Override
        public void play() {
            prepareToPlay();
            super.play();
        }

        @Override
        public void setPlayWhenReady(boolean playWhenReady) {
            if (playWhenReady) prepareToPlay();
            super.setPlayWhenReady(playWhenReady);
        }

        @Override
        public void setVolume(float volume) {
            if (Float.isFinite(volume)) {
                super.setVolume(Math.max(0, Math.min(volumeCeiling(), volume)));
            }
        }

        @Override
        public void prepare() {
            failedTracks.clear();
            super.prepare();
        }

        private void prepareToPlay() {
            if (player.getMediaItemCount() == 0) return;
            checkVolumeImmediately(true);
            if (player.getPlaybackState() == Player.STATE_IDLE) prepare();
            if (player.getPlaybackState() == Player.STATE_ENDED) player.seekToDefaultPosition();
        }
    }

    private final class PlaybackListener implements Player.Listener {
        @Override
        public void onMediaItemTransition(@Nullable MediaItem item, int reason) {
            long now = SystemClock.elapsedRealtime();
            boolean wasListening = startedListeningAt >= 0;
            accumulateListen(now);
            boolean quickSkip = !skippingUnavailable && reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                    && itemListenMs > 0 && itemListenMs < QUICK_SKIP_MS;
            skippingUnavailable = false;
            flushListen(now, quickSkip);
            listeningUri = item == null ? null : item.mediaId;
            itemListenMs = 0;
            startedListeningAt = wasListening && item != null ? now : -1;
            clearLoop();
        }

        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            long now = SystemClock.elapsedRealtime();
            if (isPlaying) {
                updateEffectSession(player.getAudioSessionId());
                checkVolumeImmediately(true);
                startedListeningAt = now;
                nextCheckpoint = now + CHECKPOINT_INTERVAL_MS;
            } else {
                flushListen(now, false);
                startedListeningAt = -1;
            }
        }

        @Override
        public void onAudioSessionIdChanged(int audioSessionId) {
            if (!destroyed) updateEffectSession(audioSessionId);
        }

        @Override
        public void onPlayerError(@NonNull PlaybackException error) {
            if (!player.getPlayWhenReady() || !canSkip(error.errorCode)) return;
            MediaItem current = player.getCurrentMediaItem();
            if (current == null) return;
            failedTracks.add(current.mediaId);
            handler.post(() -> skipFailedTrack(error));
        }

        @Override
        public void onEvents(@NonNull Player observed, @NonNull Player.Events events) {
            if (destroyed) return;
            if (!restoringQueue) {
                if (events.contains(Player.EVENT_TIMELINE_CHANGED) && queueContentsChanged()) {
                    clearLoop();
                    failedTracks.clear();
                    saveQueue();
                } else if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION,
                        Player.EVENT_REPEAT_MODE_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                        Player.EVENT_IS_PLAYING_CHANGED)
                        || (loopB < 0 && events.contains(Player.EVENT_POSITION_DISCONTINUITY))) {
                    saveCheckpoint();
                }
            }
            scheduleTick();
        }
    }

    private void onTick() {
        scheduledTickAt = -1;
        long now = SystemClock.elapsedRealtime();
        if (workoutEndsAt >= 0 && now >= workoutEndsAt) {
            flushListen(now, false);
            workoutEndsAt = -1;
            player.pause();
        }
        if (hasPlaybackIntent() && now >= nextVolumeCheck) {
            pollVolume(now, true);
            nextVolumeCheck = now + VOLUME_CHECK_INTERVAL_MS;
        }
        enforceLoop();
        if (player.isPlaying() && now >= nextCheckpoint) {
            flushListen(now, false);
            saveCheckpoint();
            nextCheckpoint = now + CHECKPOINT_INTERVAL_MS;
        }
        scheduleTick();
    }

    private boolean hasPlaybackIntent() {
        return player.getPlayWhenReady() && player.getPlaybackSuppressionReason() == Player.PLAYBACK_SUPPRESSION_REASON_NONE
                && (player.getPlaybackState() == Player.STATE_READY
                || player.getPlaybackState() == Player.STATE_BUFFERING);
    }

    private static boolean canSkip(int errorCode) {
        return switch (errorCode) {
            case PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                 PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                 PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                 PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                 PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                 PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                 PlaybackException.ERROR_CODE_DECODING_FAILED,
                 PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                 PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> true;
            default -> false;
        };
    }

    private void skipFailedTrack(PlaybackException error) {
        if (destroyed || player.getPlayerError() != error || !player.getPlayWhenReady()) return;
        Timeline timeline = player.getCurrentTimeline();
        int index = player.getCurrentMediaItemIndex();
        int repeat = player.getRepeatMode() == Player.REPEAT_MODE_ALL ? Player.REPEAT_MODE_ALL : Player.REPEAT_MODE_OFF;
        for (int attempt = 0; attempt < timeline.getWindowCount(); attempt++) {
            index = timeline.getNextWindowIndex(index, repeat, player.getShuffleModeEnabled());
            if (index == C.INDEX_UNSET) return;
            if (!failedTracks.contains(player.getMediaItemAt(index).mediaId)) {
                skippingUnavailable = true;
                player.seekToDefaultPosition(index);
                player.prepare();
                return;
            }
        }
    }

    private void updateEffectSession(int audioSessionId) {
        if (effectSessionId == audioSessionId) return;
        if (effectSessionId > 0) {
            equalizer.release();
            publishEffectSession(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION, effectSessionId);
        }
        effectSessionId = audioSessionId;
        equalizerOutputId = 0;
        if (effectSessionId > 0) {
            bindEqualizer(currentOutputRoute());
            publishEffectSession(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION, effectSessionId);
        }
    }

    private void bindEqualizer(@Nullable AudioDeviceInfo route) {
        if (route != null) equalizerOutputId = route.getId();
        equalizer.bind(listeningProfile, effectSessionId);
    }

    private void publishEffectSession(String action, int audioSessionId) {
        sendBroadcast(new Intent(action)
                .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, audioSessionId)
                .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, getPackageName())
                .putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC));
    }

    private void scheduleTick() {
        long now = SystemClock.elapsedRealtime();
        long dueAt = workoutEndsAt;
        if (hasPlaybackIntent()) {
            long playbackTick = now + (loopB < 0 ? 230 : 80);
            dueAt = dueAt < 0 ? playbackTick : Math.min(dueAt, playbackTick);
        }
        if (dueAt >= 0 && scheduledTickAt >= 0 && scheduledTickAt <= dueAt) return;
        handler.removeCallbacks(tick);
        scheduledTickAt = dueAt;
        if (dueAt >= 0) {
            handler.postDelayed(tick, Math.max(0, dueAt - now));
        }
    }

    private void onAudioDevicesChanged() {
        if (!destroyed) checkVolumeImmediately(hasPlaybackIntent());
    }

    private void checkVolumeImmediately(boolean lower) {
        long now = SystemClock.elapsedRealtime();
        nextProfileRefresh = 0;
        pollVolume(now, lower);
        if (lower) nextVolumeCheck = now + VOLUME_CHECK_INTERVAL_MS;
    }

    @Nullable
    private AudioDeviceInfo currentOutputRoute() {
        AudioTrack track = outputTrack;
        // Android reports an AudioTrack route only while that track is playing.
        if (track == null || track.getState() != AudioTrack.STATE_INITIALIZED
                || track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) return null;
        return track.getRoutedDevice();
    }

    private void refreshVolumeProfile(long now) {
        nextProfileRefresh = now + PROFILE_REFRESH_INTERVAL_MS;
        int stream = AudioManager.STREAM_MUSIC;
        maxVolume = audioManager.getStreamMaxVolume(stream);
        int minimum = audioManager.getStreamMinVolume(stream);
        volumeFixed = audioManager.isVolumeFixed() || maxVolume <= minimum;
        AudioDeviceInfo route = currentOutputRoute();
        if (route != null && route.getId() != equalizerOutputId) bindEqualizer(route);
        ListeningProtection.Profile next = ListeningProtection.resolve(audioManager, minimum, maxVolume, route);
        if (!Objects.equals(protectionProfile, next)) volumeAdjustmentFailed = false;
        protectionProfile = next;
    }

    private void pollVolume(long now, boolean lower) {
        if (audioManager == null) return;
        int stream = AudioManager.STREAM_MUSIC;
        try {
            if (now >= nextProfileRefresh) refreshVolumeProfile(now);
            currentVolume = audioManager.getStreamVolume(stream);
            int volumeLimit = protectionProfile == null ? -1 : protectionProfile.limit();
            if (!protectionEnabled || !lower || volumeFixed || volumeLimit < 0) return;
            volumeAdjustmentFailed = false;
            if (audioManager.isStreamMute(stream)) return;
            int attempts = Math.max(0, currentVolume - volumeLimit);
            while (currentVolume > volumeLimit && attempts-- > 0) {
                audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, 0);
                int updated = audioManager.getStreamVolume(stream);
                if (updated >= currentVolume) break;
                currentVolume = updated;
            }
            volumeAdjustmentFailed = currentVolume > volumeLimit;
        } catch (SecurityException unavailable) {
            volumeAdjustmentFailed = true;
        }
    }

    private int setLoopA() {
        if (!player.isCurrentMediaItemSeekable() || player.getDuration() <= MIN_LOOP_MS + MIN_DISTANCE_FROM_END_MS) {
            return SessionResult.RESULT_ERROR_INVALID_STATE;
        }
        long position = player.getCurrentPosition();
        if (position + MIN_LOOP_MS + MIN_DISTANCE_FROM_END_MS > player.getDuration()) {
            return SessionResult.RESULT_ERROR_BAD_VALUE;
        }
        clearLoop();
        loopA = position;
        loopIndex = player.getCurrentMediaItemIndex();
        return SessionResult.RESULT_SUCCESS;
    }

    private int setLoopB() {
        if (!player.isCurrentMediaItemSeekable() || loopA < 0 || !isLoopTrack()) {
            return SessionResult.RESULT_ERROR_INVALID_STATE;
        }
        long position = Math.min(player.getCurrentPosition(), player.getDuration() - MIN_DISTANCE_FROM_END_MS);
        if (position - loopA < MIN_LOOP_MS) return SessionResult.RESULT_ERROR_BAD_VALUE;
        if (loopMessage != null) loopMessage.cancel();
        loopB = position;
        loopMessage = player.createMessage((type, payload) -> enforceLoop())
                .setLooper(player.getApplicationLooper())
                .setPosition(loopIndex, loopB)
                .setDeleteAfterDelivery(false)
                .send();
        player.seekTo(loopA);
        scheduleTick();
        return SessionResult.RESULT_SUCCESS;
    }

    private void clearLoop() {
        if (loopMessage != null) {
            loopMessage.cancel();
            loopMessage = null;
        }
        loopA = -1;
        loopB = -1;
        loopIndex = C.INDEX_UNSET;
    }

    private boolean isLoopTrack() {
        return loopIndex == player.getCurrentMediaItemIndex() && player.getCurrentMediaItem() != null;
    }

    private void enforceLoop() {
        if (loopB < 0 || !isLoopTrack() || !hasPlaybackIntent()) return;
        long position = player.getCurrentPosition();
        if (position >= loopB || position + 40 < loopA) player.seekTo(loopA);
    }

    private int changeWorkout(int minutes) {
        if (minutes < 0 || minutes > 24 * 60) return SessionResult.RESULT_ERROR_BAD_VALUE;
        long now = SystemClock.elapsedRealtime();
        flushListen(now, false);
        workoutEndsAt = minutes == 0 ? -1 : now + minutes * 60_000L;
        scheduleTick();
        return SessionResult.RESULT_SUCCESS;
    }

    private void accumulateListen(long now) {
        if (startedListeningAt < 0) return;
        long elapsed = Math.max(0, now - startedListeningAt);
        pendingListenMs += elapsed;
        itemListenMs += elapsed;
        startedListeningAt = now;
    }

    private void flushListen(long now, boolean skipped) {
        accumulateListen(now);
        long elapsed = pendingListenMs;
        pendingListenMs = 0;
        String uri = listeningUri;
        if (uri == null || (elapsed == 0 && !skipped)) return;
        boolean workout = workoutEndsAt >= 0;
        uncommittedListenMs += elapsed;
        disk.execute(() -> {
            try {
                store.recordListen(uri, elapsed, skipped, workout);
                long total = store.weekListenMs();
                handler.post(() -> {
                    savedWeekListenMs = total;
                    uncommittedListenMs -= elapsed;
                });
            } catch (RuntimeException error) {
                Log.w(TAG, "Could not save listening history", error);
                handler.post(() -> uncommittedListenMs -= elapsed);
            }
        });
    }

    private void refreshWeekIfDue(long now) {
        if (now < nextWeekRefresh) return;
        nextWeekRefresh = now + 60_000;
        disk.execute(() -> {
            try {
                long total = store.weekListenMs();
                handler.post(() -> savedWeekListenMs = total);
            } catch (RuntimeException error) {
                Log.w(TAG, "Could not read listening history", error);
            }
        });
    }

    private Bundle makeStatus() {
        long now = SystemClock.elapsedRealtime();
        refreshWeekIfDue(now);
        boolean playing = hasPlaybackIntent();
        if (!playing) pollVolume(now, false);
        ListeningProtection.Profile profile = protectionProfile;
        int volumeLimit = !protectionEnabled || profile == null ? -1 : profile.limit();
        boolean adjustmentUnavailable = protectionEnabled && (volumeFixed || volumeLimit < 0 || volumeAdjustmentFailed);
        float androidAttenuation = profile == null ? Float.NaN
                : ListeningProtection.readAttenuation(audioManager, profile, currentVolume);
        long currentListen = startedListeningAt < 0 ? 0 : now - startedListeningAt;
        Bundle status = new Bundle();
        status.putLong(STATUS_A_MS, loopA);
        status.putLong(STATUS_B_MS, loopB);
        status.putLong(STATUS_WORKOUT_REMAINING_MS, workoutEndsAt < 0 ? -1 : Math.max(0, workoutEndsAt - now));
        status.putLong(STATUS_WEEK_LISTEN_MS, savedWeekListenMs + uncommittedListenMs + pendingListenMs + currentListen);
        status.putInt(STATUS_AUDIO_SESSION_ID, player.getAudioSessionId());
        status.putInt(STATUS_GAIN_PERCENT, Math.round(volumeCeiling() * 100));
        status.putString(STATUS_LISTENING_PROFILE, listeningProfile.name());
        status.putBoolean(STATUS_LISTENING_PROFILE_ACTIVE, equalizer.isActive());
        status.putBoolean(STATUS_PROTECTION_ENABLED, protectionEnabled);
        status.putInt(STATUS_VOLUME_LIMIT_STEP, volumeLimit);
        status.putInt(STATUS_VOLUME_MAX_STEP, maxVolume);
        status.putInt(STATUS_VOLUME_CURRENT_STEP, currentVolume);
        status.putString(STATUS_OUTPUT_TYPE, (profile == null ? ListeningProtection.Output.UNKNOWN : profile.output()).name());
        status.putBoolean(STATUS_OUTPUT_REPORTED, profile != null && profile.routeReported());
        status.putFloat(STATUS_ANDROID_ATTENUATION_DB, androidAttenuation);
        status.putBoolean(STATUS_VOLUME_CURVE_USED, protectionEnabled && profile != null && profile.curveUsed());
        status.putBoolean(STATUS_VOLUME_LIMIT_ACTIVE, protectionEnabled && playing && !adjustmentUnavailable
                && currentVolume >= 0 && currentVolume <= volumeLimit);
        status.putBoolean(STATUS_VOLUME_ADJUSTMENT_UNAVAILABLE, adjustmentUnavailable);
        return status;
    }

    private boolean queueContentsChanged() {
        if (previousQueue.size() != player.getMediaItemCount()) return true;
        for (int i = 0; i < previousQueue.size(); i++) {
            if (!Objects.equals(previousQueue.get(i), player.getMediaItemAt(i))) return true;
        }
        return false;
    }

    private void restoreQueue(PlaybackQueue.Saved saved) {
        if (destroyed || queueRevision != null || player.getMediaItemCount() != 0) return;
        restoringQueue = true;
        PlaybackQueue.Checkpoint checkpoint = saved.position();
        queueRevision = checkpoint.revision();
        previousQueue = saved.items();
        player.setRepeatMode(checkpoint.repeatMode());
        player.setShuffleModeEnabled(checkpoint.shuffle());
        if (!previousQueue.isEmpty()) player.setMediaItems(previousQueue, checkpoint.index(), checkpoint.millis());
        restoringQueue = false;
    }

    private void saveQueue() {
        queueRevision = UUID.randomUUID().toString();
        List<MediaItem> items = new ArrayList<>(player.getMediaItemCount());
        for (int i = 0; i < player.getMediaItemCount(); i++) items.add(player.getMediaItemAt(i));
        previousQueue = items;
        PlaybackQueue.Checkpoint checkpoint = makeCheckpoint();
        disk.execute(() -> savedQueue.writeItems(items, checkpoint));
    }

    private void saveCheckpoint() {
        if (queueRevision == null) return;
        PlaybackQueue.Checkpoint checkpoint = makeCheckpoint();
        disk.execute(() -> savedQueue.writeCheckpoint(checkpoint));
    }

    private PlaybackQueue.Checkpoint makeCheckpoint() {
        return new PlaybackQueue.Checkpoint(queueRevision, player.getCurrentMediaItemIndex(),
                player.getCurrentPosition(), player.getRepeatMode(), player.getShuffleModeEnabled());
    }
}
