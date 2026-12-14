// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.AtomicFile;
import android.util.Log;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.Player;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Local playback state. Queue changes and frequent position checkpoints use separate files. */
final class PlaybackQueue {
    private static final String TAG = "EvoMusicaQueue";
    private final AtomicFile queueFile;
    private final SharedPreferences position;

    PlaybackQueue(Context context) {
        queueFile = new AtomicFile(new File(context.getFilesDir(), "playback-queue.json"));
        position = context.getSharedPreferences("playback-position", Context.MODE_PRIVATE);
    }

    record Checkpoint(String revision, int index, long millis, int repeatMode, boolean shuffle) {}

    record Saved(List<MediaItem> items, Checkpoint position) {}

    Saved read() {
        try {
            JSONObject contents = new JSONObject(new String(queueFile.readFully(), StandardCharsets.UTF_8));
            String revision = contents.getString("revision");
            JSONArray entries = contents.getJSONArray("items");
            List<MediaItem> items = new ArrayList<>(entries.length());
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                Uri uri = Uri.parse(entry.getString("uri"));
                if (!"content".equals(uri.getScheme())) {
                    throw new JSONException("Unexpected media URI scheme");
                }
                MediaItem.Builder item = new MediaItem.Builder().setUri(uri)
                        .setMediaId(entry.getString("id"))
                        .setMediaMetadata(new MediaMetadata.Builder()
                                .setTitle(entry.optString("title", null))
                                .setArtist(entry.optString("artist", null))
                                .setAlbumTitle(entry.optString("album", null))
                                .build());
                if (entry.has("mime")) item.setMimeType(entry.getString("mime"));
                items.add(item.build());
            }
            if (!revision.equals(position.getString("revision", null))) {
                return new Saved(items, new Checkpoint(revision, 0, 0, Player.REPEAT_MODE_OFF, false));
            }
            int index = Math.max(0, Math.min(items.size() - 1, position.getInt("index", 0)));
            int repeat = position.getInt("repeat", Player.REPEAT_MODE_OFF);
            if (repeat < Player.REPEAT_MODE_OFF || repeat > Player.REPEAT_MODE_ALL) {
                repeat = Player.REPEAT_MODE_OFF;
            }
            return new Saved(items, new Checkpoint(revision, index,
                    Math.max(0, position.getLong("millis", 0)), repeat,
                    position.getBoolean("shuffle", false)));
        } catch (FileNotFoundException empty) {
            return null;
        } catch (IOException | JSONException | ClassCastException malformed) {
            Log.w(TAG, "Could not restore the queue", malformed);
            return null;
        }
    }

    void writeItems(List<MediaItem> items, Checkpoint checkpoint) {
        FileOutputStream stream = null;
        try {
            JSONArray entries = new JSONArray();
            for (MediaItem item : items) {
                MediaItem.LocalConfiguration local = item.localConfiguration;
                if (local == null || !"content".equals(local.uri.getScheme())) {
                    throw new JSONException("Missing local media URI");
                }
                JSONObject entry = new JSONObject();
                entry.put("id", item.mediaId);
                entry.put("uri", local.uri.toString());
                entry.put("mime", local.mimeType);
                putText(entry, "title", item.mediaMetadata.title);
                putText(entry, "artist", item.mediaMetadata.artist);
                putText(entry, "album", item.mediaMetadata.albumTitle);
                entries.put(entry);
            }
            JSONObject contents = new JSONObject();
            contents.put("revision", checkpoint.revision());
            contents.put("items", entries);
            stream = queueFile.startWrite();
            stream.write(contents.toString().getBytes(StandardCharsets.UTF_8));
            queueFile.finishWrite(stream);
            stream = null;
            writeCheckpoint(checkpoint);
        } catch (IOException | JSONException failure) {
            if (stream != null) queueFile.failWrite(stream);
            Log.w(TAG, "Could not save the queue", failure);
        }
    }

    void writeCheckpoint(Checkpoint checkpoint) {
        position.edit()
                .putString("revision", checkpoint.revision())
                .putInt("index", checkpoint.index())
                .putLong("millis", checkpoint.millis())
                .putInt("repeat", checkpoint.repeatMode())
                .putBoolean("shuffle", checkpoint.shuffle())
                .apply();
    }

    private static void putText(JSONObject entry, String key, CharSequence value) throws JSONException {
        if (value != null) entry.put(key, value.toString());
    }
}
