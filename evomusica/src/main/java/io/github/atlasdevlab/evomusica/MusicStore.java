// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class MusicStore {
    private static final String TRACK_COLUMNS =
            "t.uri, t.title, t.artist, t.album, t.duration_ms, t.mime, t.artwork_uri, t.favorite";
    private static final String TITLE_ORDER = "t.title COLLATE NOCASE, t.artist COLLATE NOCASE, t.uri";
    private static final int MAX_LYRICS_LENGTH = 256_000;
    private static Db sharedDatabase;

    private final Db database;

    public MusicStore(Context context) {
        synchronized (MusicStore.class) {
            if (sharedDatabase == null) {
                sharedDatabase = new Db(context.getApplicationContext());
            }
            database = sharedDatabase;
        }
    }

    public record Track(String uri, String title, String artist, String album, long durationMs,
                        String mimeType, String artworkUri, boolean favorite) { }

    public record Playlist(long id, String name, int trackCount) { }

    record Imported(Track track, String lyrics) { }

    public List<Track> tracks() {
        return queryTracks("FROM tracks t ORDER BY " + TITLE_ORDER, null);
    }

    public Track track(String uri) {
        List<Track> result = queryTracks("FROM tracks t WHERE t.uri = ?", new String[]{uri});
        return result.isEmpty() ? null : result.get(0);
    }

    public List<Track> favorites() {
        return queryTracks("FROM tracks t WHERE t.favorite = 1 ORDER BY " + TITLE_ORDER, null);
    }

    public List<Track> recommended(boolean workout) {
        String contextWeight = workout ? " + 2.5 * MIN(8, COALESCE(s.workout_ms, 0) / 120000.0)" : "";
        long monthAgo = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30);
        return queryTracks("""
                FROM tracks t LEFT JOIN (
                    SELECT uri, SUM(played_ms) AS played_ms, SUM(skipped) AS skips,
                        SUM(CASE WHEN workout = 1 THEN played_ms ELSE 0 END) AS workout_ms
                    FROM listens WHERE recorded_at >= ? GROUP BY uri
                ) s ON t.uri = s.uri
                ORDER BY (8 * t.favorite + MIN(16, COALESCE(s.played_ms, 0) / 120000.0)
                    - 1.5 * MIN(8, COALESCE(s.skips, 0))
                """ + contextWeight + ") DESC, " + TITLE_ORDER + " LIMIT 60",
                new String[]{Long.toString(monthAgo)});
    }

    public List<Track> playlistTracks(long id) {
        return queryTracks("""
                FROM playlist_tracks p JOIN tracks t ON p.uri = t.uri
                WHERE p.playlist_id = ? ORDER BY p.position
                """, new String[]{Long.toString(id)});
    }

    private List<Track> queryTracks(String from, String[] arguments) {
        List<Track> tracks = new ArrayList<>();
        try (Cursor cursor = database.getReadableDatabase().rawQuery(
                "SELECT " + TRACK_COLUMNS + " " + from, arguments)) {
            while (cursor.moveToNext()) {
                tracks.add(new Track(cursor.getString(0), cursor.getString(1), cursor.getString(2),
                        cursor.getString(3), cursor.getLong(4), cursor.getString(5),
                        cursor.getString(6), cursor.getInt(7) != 0));
            }
        }
        return tracks;
    }

    public List<Playlist> playlists() {
        List<Playlist> playlists = new ArrayList<>();
        try (Cursor cursor = database.getReadableDatabase().rawQuery("""
                SELECT p.id, p.name, COUNT(pt.uri) FROM playlists p
                    LEFT JOIN playlist_tracks pt ON p.id = pt.playlist_id
                GROUP BY p.id ORDER BY p.name COLLATE NOCASE
                """, null)) {
            while (cursor.moveToNext()) {
                playlists.add(new Playlist(cursor.getLong(0), cursor.getString(1), cursor.getInt(2)));
            }
        }
        return playlists;
    }

    public long createPlaylist(String name) {
        return database.getWritableDatabase().insertOrThrow("playlists", null, playlistValues(name));
    }

    public void renamePlaylist(long id, String name) {
        database.getWritableDatabase().update("playlists", playlistValues(name), "id = ?", idArgument(id));
    }

    private ContentValues playlistValues(String name) {
        String trimmed = name.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Inserisci il nome della playlist.");
        }
        ContentValues values = new ContentValues();
        values.put("name", trimmed);
        return values;
    }

    public void deletePlaylist(long id) {
        database.getWritableDatabase().delete("playlists", "id = ?", idArgument(id));
    }

    public int appendTracks(long id, List<String> uris) {
        SQLiteDatabase writable = database.getWritableDatabase();
        writable.beginTransaction();
        try {
            if (DatabaseUtils.longForQuery(writable,
                    "SELECT COUNT(*) FROM playlists WHERE id = ?", idArgument(id)) == 0) {
                return 0;
            }
            long position = DatabaseUtils.longForQuery(writable,
                    "SELECT COALESCE(MAX(position), -1) + 1 FROM playlist_tracks WHERE playlist_id = ?",
                    idArgument(id));
            int added = 0;
            try (SQLiteStatement insert = writable.compileStatement("""
                    INSERT OR IGNORE INTO playlist_tracks (playlist_id, uri, position)
                    SELECT ?, uri, ? FROM tracks WHERE uri = ?
                    """)) {
                insert.bindLong(1, id);
                for (String uri : uris) {
                    insert.bindLong(2, position);
                    insert.bindString(3, uri);
                    if (insert.executeInsert() != -1) {
                        added++;
                        position++;
                    }
                }
            }
            writable.setTransactionSuccessful();
            return added;
        } finally {
            writable.endTransaction();
        }
    }

    public void removeTrack(long id, String uri) {
        database.getWritableDatabase().delete("playlist_tracks", "playlist_id = ? AND uri = ?",
                new String[]{Long.toString(id), uri});
    }

    private static String[] idArgument(long id) {
        return new String[]{Long.toString(id)};
    }

    public boolean toggleFavorite(String uri) {
        SQLiteDatabase writable = database.getWritableDatabase();
        writable.beginTransaction();
        try {
            String[] arguments = {uri};
            writable.execSQL("UPDATE tracks SET favorite = 1 - favorite WHERE uri = ?", arguments);
            boolean favorite = DatabaseUtils.longForQuery(writable,
                    "SELECT COUNT(*) FROM tracks WHERE uri = ? AND favorite = 1", arguments) > 0;
            writable.setTransactionSuccessful();
            return favorite;
        } finally {
            writable.endTransaction();
        }
    }

    public String lyrics(String uri) {
        try (Cursor cursor = database.getReadableDatabase().rawQuery(
                "SELECT body FROM lyrics WHERE uri = ?", new String[]{uri})) {
            return cursor.moveToFirst() ? cursor.getString(0) : "";
        }
    }

    public void saveLyrics(String uri, String text) {
        SQLiteDatabase writable = database.getWritableDatabase();
        if (text == null || text.trim().isEmpty()) {
            writable.delete("lyrics", "uri = ?", new String[]{uri});
        } else {
            writable.insertWithOnConflict("lyrics", null, lyricValues(uri, text), SQLiteDatabase.CONFLICT_REPLACE);
        }
    }

    private static ContentValues lyricValues(String uri, String text) {
        ContentValues values = new ContentValues();
        values.put("uri", uri);
        values.put("body", text.substring(0, Math.min(MAX_LYRICS_LENGTH, text.length())));
        return values;
    }

    public void recordListen(String uri, long playedMs, boolean skipped, boolean workout) {
        if (playedMs <= 0 && !skipped) {
            return;
        }
        ContentValues values = new ContentValues();
        values.put("uri", uri);
        values.put("played_ms", Math.max(0, playedMs));
        values.put("skipped", skipped);
        values.put("workout", workout);
        values.put("recorded_at", System.currentTimeMillis());
        database.getWritableDatabase().insertOrThrow("listens", null, values);
    }

    public long weekListenMs() {
        long weekAgo = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7);
        return DatabaseUtils.longForQuery(database.getReadableDatabase(), """
                SELECT COALESCE(SUM(played_ms), 0) FROM listens WHERE recorded_at >= ?
                """, new String[]{Long.toString(weekAgo)});
    }

    int saveImport(List<Imported> imported) {
        int added = 0;
        SQLiteDatabase writable = database.getWritableDatabase();
        writable.beginTransaction();
        try {
            for (Imported item : imported) {
                Track track = item.track();
                ContentValues values = new ContentValues();
                values.put("uri", track.uri());
                values.put("title", track.title());
                putMetadata(values, "artist", track.artist());
                putMetadata(values, "album", track.album());
                putMetadata(values, "mime", track.mimeType());
                putMetadata(values, "artwork_uri", track.artworkUri());
                if (track.durationMs() > 0) {
                    values.put("duration_ms", track.durationMs());
                }
                if (writable.insertWithOnConflict("tracks", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1) {
                    added++;
                } else {
                    writable.update("tracks", values, "uri = ?", new String[]{track.uri()});
                }
                if (item.lyrics() != null && !item.lyrics().trim().isEmpty()) {
                    writable.insertWithOnConflict("lyrics", null, lyricValues(track.uri(), item.lyrics()),
                            SQLiteDatabase.CONFLICT_IGNORE);
                }
            }
            writable.setTransactionSuccessful();
            return added;
        } finally {
            writable.endTransaction();
        }
    }

    private static void putMetadata(ContentValues values, String column, String value) {
        if (value != null && !value.isEmpty()) {
            values.put(column, value);
        }
    }

    private static final class Db extends SQLiteOpenHelper {
        Db(Context context) {
            super(context, "evomusica.db", null, 1);
            setWriteAheadLoggingEnabled(true);
        }

        @Override public void onConfigure(SQLiteDatabase db) {
            db.setForeignKeyConstraintsEnabled(true);
        }

        @Override public void onCreate(SQLiteDatabase db) {
            db.execSQL("""
                    CREATE TABLE tracks (uri TEXT PRIMARY KEY NOT NULL, title TEXT NOT NULL,
                        artist TEXT NOT NULL DEFAULT '', album TEXT NOT NULL DEFAULT '',
                        duration_ms INTEGER NOT NULL DEFAULT 0, mime TEXT NOT NULL DEFAULT '',
                        artwork_uri TEXT, favorite INTEGER NOT NULL DEFAULT 0)
                    """);
            db.execSQL("""
                    CREATE TABLE playlists (id INTEGER PRIMARY KEY, name TEXT NOT NULL COLLATE NOCASE UNIQUE)
                    """);
            db.execSQL("""
                    CREATE TABLE playlist_tracks (playlist_id INTEGER REFERENCES playlists(id) ON DELETE CASCADE,
                        uri TEXT REFERENCES tracks(uri) ON DELETE CASCADE, position INTEGER NOT NULL,
                        PRIMARY KEY (playlist_id, uri), UNIQUE (playlist_id, position))
                    """);
            db.execSQL("""
                    CREATE TABLE lyrics (uri TEXT PRIMARY KEY REFERENCES tracks(uri) ON DELETE CASCADE,
                        body TEXT NOT NULL)
                    """);
            db.execSQL("""
                    CREATE TABLE listens (id INTEGER PRIMARY KEY, uri TEXT NOT NULL, played_ms INTEGER NOT NULL,
                        skipped INTEGER NOT NULL, workout INTEGER NOT NULL, recorded_at INTEGER NOT NULL)
                    """);
            db.execSQL("CREATE INDEX listens_recorded_at ON listens(recorded_at)");
        }

        @Override public void onUpgrade(SQLiteDatabase db, int from, int to) {
            throw new IllegalStateException("Unsupported upgrade from " + from + " to " + to);
        }
    }
}
