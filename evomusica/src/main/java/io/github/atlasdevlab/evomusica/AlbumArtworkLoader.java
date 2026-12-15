// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.LruCache;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Loads the current track's embedded cover. Calls and callbacks are confined to the main thread. */
public final class AlbumArtworkLoader implements AutoCloseable {
    private static final int MAX_EDGE = 480;
    private static final int MAX_SOURCE_EDGE = 32_768;
    private static final int MAX_ARTWORK_BYTES = 16 * 1024 * 1024;
    private static final int CACHE_BYTES = 6 * 1024 * 1024;
    private static final long MISSING_TTL_MS = TimeUnit.MINUTES.toMillis(2);

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final LruCache<String, CachedArtwork> cache = new LruCache<>(CACHE_BYTES) {
        @Override protected int sizeOf(String uri, CachedArtwork artwork) {
            Bitmap bitmap = artwork.bitmap();
            return bitmap == null ? 4096 : Math.max(4096, bitmap.getAllocationByteCount());
        }
    };

    private Future<?> pending;
    private volatile long generation;
    private volatile boolean closed;

    public AlbumArtworkLoader(Context context) {
        this.context = context.getApplicationContext();
    }

    /** A null URI cancels the last request and clears the artwork. */
    public void load(String trackUri, byte[] preferredArtwork, Consumer<Bitmap> onLoaded) {
        requireMainThread();
        if (closed) return;

        long request = ++generation;
        cancelPending();
        if (trackUri == null) {
            onLoaded.accept(null);
            return;
        }
        pending = worker.submit(() -> {
            Bitmap artwork = resolve(trackUri, preferredArtwork, request);
            if (isCurrent(request)) {
                main.post(() -> {
                    if (isCurrent(request)) onLoaded.accept(artwork);
                });
            }
        });
    }

    private Bitmap resolve(String trackUri, byte[] preferredArtwork, long request) {
        Uri uri = Uri.parse(trackUri);
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) || !isCurrent(request)) return null;

        byte[] signature = isUsable(preferredArtwork) ? signature(preferredArtwork) : null;
        CachedArtwork existing = cache.get(trackUri);
        if (existing != null && (signature == null || Arrays.equals(signature, existing.signature()))
                && (existing.bitmap() != null || SystemClock.elapsedRealtime() < existing.missingUntil())) {
            return existing.bitmap();
        }
        Bitmap artwork = decode(preferredArtwork);
        if (artwork == null && isCurrent(request)) {
            artwork = readEmbedded(uri);
        }
        if (isCurrent(request)) {
            cache.put(trackUri, new CachedArtwork(artwork, signature, SystemClock.elapsedRealtime() + MISSING_TTL_MS));
        }
        return artwork;
    }

    private Bitmap readEmbedded(Uri uri) {
        try (MediaMetadataRetriever metadata = new MediaMetadataRetriever()) {
            metadata.setDataSource(context, uri);
            return decode(metadata.getEmbeddedPicture());
        } catch (IOException | RuntimeException | OutOfMemoryError unavailable) {
            return null;
        }
    }

    private static Bitmap decode(byte[] encoded) {
        if (!isUsable(encoded)) return null;

        Bitmap decoded = null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(encoded, 0, encoded.length, bounds);
            int largest = Math.max(bounds.outWidth, bounds.outHeight);
            if (bounds.outWidth < 1 || bounds.outHeight < 1 || largest > MAX_SOURCE_EDGE) return null;

            BitmapFactory.Options scaled = new BitmapFactory.Options();
            scaled.inSampleSize = 1;
            while (largest / scaled.inSampleSize >= MAX_EDGE * 2) scaled.inSampleSize *= 2;
            decoded = BitmapFactory.decodeByteArray(encoded, 0, encoded.length, scaled);
            if (decoded == null) return null;

            int width = decoded.getWidth();
            int height = decoded.getHeight();
            int largestDecoded = Math.max(width, height);
            if (largestDecoded <= MAX_EDGE) return decoded;

            Bitmap result = Bitmap.createScaledBitmap(decoded, Math.max(1, width * MAX_EDGE / largestDecoded),
                    Math.max(1, height * MAX_EDGE / largestDecoded), true);
            decoded.recycle();
            return result;
        } catch (RuntimeException | OutOfMemoryError invalid) {
            if (decoded != null) decoded.recycle();
            return null;
        }
    }

    private static byte[] signature(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new AssertionError(unavailable);
        }
    }

    private static boolean isUsable(byte[] bytes) {
        return bytes != null && bytes.length > 0 && bytes.length <= MAX_ARTWORK_BYTES;
    }

    private boolean isCurrent(long request) {
        return !closed && generation == request;
    }

    private void cancelPending() {
        if (pending != null) pending.cancel(true);
        pending = null;
    }

    private void requireMainThread() {
        if (Looper.myLooper() != main.getLooper()) throw new IllegalStateException("Use the main thread");
    }

    @Override public void close() {
        requireMainThread();
        if (closed) return;

        closed = true;
        cancelPending();
        worker.shutdownNow();
        main.removeCallbacksAndMessages(null);
        cache.evictAll();
    }

    private record CachedArtwork(Bitmap bitmap, byte[] signature, long missingUntil) { }
}
