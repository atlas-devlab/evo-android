// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.OpenableColumns;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class MusicImport {
    private static final String LOG_TAG = "EvoMusicaImport";
    private static final int READ_GRANT = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static final int PERSISTENT_READ = READ_GRANT | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION;
    private static final int MAX_LYRIC_BYTES = 500_000;
    private static final int MAX_ID3_TAG = 4 * 1024 * 1024;
    private static final int IMPORT_BATCH_SIZE = 32;
    private static final Set<String> AUDIO_EXTENSIONS = new HashSet<>(Arrays.asList(
            "mp3", "mp2", "m4a", "m4b", "aac", "adts", "flac", "ogg", "oga", "opus", "wav", "wave",
            "mka", "amr", "awb", "ac3", "ec3", "eac3", "aif", "aiff", "ape", "wma", "wv", "tta",
            "m4r", "alac", "caf", "dts", "dsf", "dff"));
    private static final Set<String> MULTIMEDIA_EXTENSIONS = new HashSet<>(Arrays.asList(
            "mp4", "m4v", "mov", "webm", "mkv", "ts", "m2ts", "mpg", "mpeg", "3gp", "3g2"));
    private static final String LRC_TIME = "(\\d{1,5}):([0-5]?\\d)(?:[.:](\\d{1,3}))?";
    private static final Pattern TIME_TAG = Pattern.compile("\\[" + LRC_TIME + "\\]");
    private static final Pattern WORD_TAG = Pattern.compile("<" + LRC_TIME + ">");
    private static final Pattern OFFSET_TAG = Pattern.compile("\\[offset:\\s*([+-]?\\d{1,9})\\s*\\]",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern METADATA_TAG = Pattern.compile("\\[(?:ar|al|ti|au|by|length|re|ve|la):[^\\]]*\\]",
            Pattern.CASE_INSENSITIVE);

    private final Context context;
    private final ContentResolver resolver;
    private final MusicStore store;

    public MusicImport(Context context, MusicStore store) {
        this.context = context.getApplicationContext();
        this.resolver = this.context.getContentResolver();
        this.store = store;
    }

    public static Intent filesIntent() {
        // Audio MIME labels vary across document providers, especially for less common formats.
        return new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true).addFlags(PERSISTENT_READ);
    }

    public static Intent folderIntent() {
        return new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(PERSISTENT_READ | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
    }

    public static Intent lyricsIntent() {
        return new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").addFlags(READ_GRANT);
    }

    public static List<Uri> resultUris(Intent result) {
        if (result == null) {
            return Collections.emptyList();
        }
        Set<Uri> uris = new LinkedHashSet<>();
        if (result.getData() != null) {
            uris.add(result.getData());
        }
        ClipData clips = result.getClipData();
        if (clips != null) {
            for (int i = 0; i < clips.getItemCount(); i++) {
                Uri uri = clips.getItemAt(i).getUri();
                if (uri != null) {
                    uris.add(uri);
                }
            }
        }
        return new ArrayList<>(uris);
    }

    public int importFiles(List<Uri> uris, int intentFlags) {
        List<DocumentEntry> files = new ArrayList<>();
        Map<String, DocumentEntry> sidecars = new HashMap<>();
        for (Uri uri : uris) {
            if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
                continue;
            }
            DocumentEntry file;
            try {
                file = describe(uri);
            } catch (RuntimeException e) {
                Log.w(LOG_TAG, "Could not read the selected document", e);
                continue;
            }
            if (isLyricFile(file.name())) {
                indexSidecar(sidecars, file);
            } else if (isAudioCandidate(file)) {
                // Secure all long-lived grants before doing any potentially slow metadata retrieval.
                try {
                    retainAccess(uri, intentFlags);
                    files.add(file);
                } catch (SecurityException e) {
                    Log.w(LOG_TAG, "Could not keep read access to a selected audio document", e);
                }
            }
        }
        return importEntries(files, sidecars);
    }

    public int importFolder(Uri treeUri, int intentFlags) {
        retainAccess(treeUri, intentFlags);
        ArrayDeque<String> pending = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        String rootId = DocumentsContract.getTreeDocumentId(treeUri);
        pending.add(rootId);
        int added = 0;
        while (!pending.isEmpty()) {
            String folderId = pending.removeFirst();
            if (!visited.add(folderId)) {
                continue;
            }
            List<DocumentEntry> files = new ArrayList<>();
            Map<String, DocumentEntry> sidecars = new HashMap<>();
            try (Cursor cursor = resolver.query(
                    DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, folderId),
                    new String[]{Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
                            Document.COLUMN_MIME_TYPE}, null, null, null)) {
                if (cursor == null) {
                    continue;
                }
                while (cursor.moveToNext()) {
                    String id = cursor.getString(0);
                    String mime = cursor.getString(2);
                    if (Document.MIME_TYPE_DIR.equals(mime)) {
                        pending.addLast(id);
                    } else {
                        Uri uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id);
                        DocumentEntry item = new DocumentEntry(uri, fallbackName(cursor.getString(1), uri), mime);
                        if (isLyricFile(item.name())) {
                            indexSidecar(sidecars, item);
                        } else if (isAudioCandidate(item)) {
                            files.add(item);
                        }
                    }
                }
            } catch (SecurityException e) {
                if (rootId.equals(folderId)) {
                    throw e;
                }
                Log.w(LOG_TAG, "Could not open a subfolder", e);
            }
            added += importEntries(files, sidecars);
        }
        return added;
    }

    private void retainAccess(Uri uri, int flags) {
        if ((flags & READ_GRANT) == 0) {
            throw new SecurityException("Il provider non ha concesso accesso al file.");
        }
        resolver.takePersistableUriPermission(uri, READ_GRANT);
    }

    private DocumentEntry describe(Uri uri) {
        String name = null;
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                name = cursor.getString(0);
            }
        }
        return new DocumentEntry(uri, fallbackName(name, uri), resolver.getType(uri));
    }

    private static String fallbackName(String name, Uri uri) {
        if (name != null && !name.trim().isEmpty()) {
            return name;
        }
        String lastSegment = uri.getLastPathSegment();
        return lastSegment == null || lastSegment.isEmpty() ? "Brano senza titolo" : lastSegment;
    }

    private int importEntries(List<DocumentEntry> files, Map<String, DocumentEntry> sidecars) {
        int added = 0;
        List<MusicStore.Imported> batch = new ArrayList<>(IMPORT_BATCH_SIZE);
        for (DocumentEntry file : files) {
            MusicStore.Track track = readTrack(file);
            if (track == null) {
                continue;
            }
            String lyrics = null;
            DocumentEntry sidecar = sidecars.get(stem(file.name()).toLowerCase(Locale.ROOT));
            if (sidecar != null) {
                try {
                    lyrics = readLyrics(sidecar.uri());
                } catch (IOException | RuntimeException e) {
                    Log.w(LOG_TAG, "Could not read the matching lyric file", e);
                }
            }
            if ((lyrics == null || lyrics.trim().isEmpty()) && extension(file.name()).equals("mp3")) {
                lyrics = readMp3Lyrics(file.uri());
            }
            batch.add(new MusicStore.Imported(track, lyrics));
            if (batch.size() == IMPORT_BATCH_SIZE) {
                added += store.saveImport(batch);
                batch.clear();
            }
        }
        return batch.isEmpty() ? added : added + store.saveImport(batch);
    }

    void importVerifiedMp3Batch(Map<String, Uri> files) {
        List<MusicStore.Imported> tracks = new ArrayList<>(files.size());
        for (Map.Entry<String, Uri> file : files.entrySet()) {
            DocumentEntry entry = new DocumentEntry(file.getValue(), file.getKey(), "audio/mpeg");
            tracks.add(new MusicStore.Imported(readTrack(entry), readMp3Lyrics(entry.uri())));
        }
        // The entire verified USB batch becomes visible in a single database transaction.
        store.saveImport(tracks);
    }

    private MusicStore.Track readTrack(DocumentEntry file) {
        String title = stem(file.name());
        String artist = "";
        String album = "";
        String mime = file.mime();
        long duration = 0;
        boolean audioKnown = isAudioType(mime) || AUDIO_EXTENSIONS.contains(extension(file.name()));
        MediaMetadataRetriever metadata = new MediaMetadataRetriever();
        try {
            metadata.setDataSource(context, file.uri());
            if (!audioKnown && !"yes".equals(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))) {
                return null;
            }
            title = metadataValue(metadata, MediaMetadataRetriever.METADATA_KEY_TITLE, title);
            artist = metadataValue(metadata, MediaMetadataRetriever.METADATA_KEY_ARTIST, artist);
            album = metadataValue(metadata, MediaMetadataRetriever.METADATA_KEY_ALBUM, album);
            mime = metadataValue(metadata, MediaMetadataRetriever.METADATA_KEY_MIMETYPE, mime);
            duration = parseDuration(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
        } catch (RuntimeException e) {
            // Metadata extraction and playback support differ. Give the player a chance for known audio files.
            if (!audioKnown) {
                return null;
            }
        } finally {
            try {
                metadata.release();
            } catch (IOException | RuntimeException e) {
                Log.w(LOG_TAG, "Could not close the Android metadata reader", e);
            }
        }
        return new MusicStore.Track(file.uri().toString(), title, artist, album, duration,
                mime == null ? "" : mime, null, false);
    }

    private static String metadataValue(MediaMetadataRetriever metadata, int key, String fallback) {
        String value = metadata.extractMetadata(key);
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }

    private static long parseDuration(String value) {
        try {
            return value == null ? 0 : Math.max(0, Long.parseLong(value));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static boolean isAudioCandidate(DocumentEntry file) {
        String extension = extension(file.name());
        return isAudioType(file.mime()) || AUDIO_EXTENSIONS.contains(extension)
                || MULTIMEDIA_EXTENSIONS.contains(extension);
    }

    private static boolean isAudioType(String mime) {
        return mime != null && mime.startsWith("audio/");
    }

    private static boolean isLyricFile(String name) {
        String extension = extension(name);
        return extension.equals("lrc") || extension.equals("txt");
    }

    private static void indexSidecar(Map<String, DocumentEntry> sidecars, DocumentEntry file) {
        String key = stem(file.name()).toLowerCase(Locale.ROOT);
        if (extension(file.name()).equals("lrc")) {
            sidecars.put(key, file);
        } else {
            sidecars.putIfAbsent(key, file);
        }
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private static String stem(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    public String readLyrics(Uri uri) throws IOException {
        try (InputStream stream = resolver.openInputStream(uri)) {
            if (stream == null) {
                throw new IOException("Il file del testo non è disponibile.");
            }
            byte[] buffer = new byte[4096];
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            int count;
            while ((count = stream.read(buffer)) != -1) {
                if (bytes.size() + count > MAX_LYRIC_BYTES) {
                    throw new IOException("Il file del testo è troppo grande.");
                }
                bytes.write(buffer, 0, count);
            }
            String text = decodeText(bytes.toByteArray()).trim();
            if (text.indexOf('\0') >= 0) {
                throw new IOException("Scegli un file di testo TXT o LRC.");
            }
            return text;
        }
    }

    private static String decodeText(byte[] data) {
        if (data.length >= 2 && (((data[0] & 255) == 255 && (data[1] & 255) == 254)
                || ((data[0] & 255) == 254 && (data[1] & 255) == 255))) {
            return new String(data, StandardCharsets.UTF_16);
        }
        int start = data.length >= 3 && (data[0] & 255) == 239 && (data[1] & 255) == 187
                && (data[2] & 255) == 191 ? 3 : 0;
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data, start, data.length - start)).toString();
        } catch (CharacterCodingException e) {
            return new String(data, start, data.length - start, Charset.forName("windows-1252"));
        }
    }

    public static Lyrics parseLyrics(String text) {
        List<LyricLine> timed = new ArrayList<>();
        StringBuilder plain = new StringBuilder();
        long offsetMs = 0;
        for (String line : text.split("\\r\\n|\\n|\\r", -1)) {
            String value = line.trim();
            Matcher offset = OFFSET_TAG.matcher(value);
            if (offset.matches()) {
                offsetMs = Long.parseLong(offset.group(1));
                continue;
            }
            if (METADATA_TAG.matcher(value).matches()) {
                continue;
            }
            Matcher timestamp = TIME_TAG.matcher(value);
            List<Long> timestamps = new ArrayList<>();
            int start = 0;
            while (timestamp.find() && timestamp.start() == start) {
                long seconds = Long.parseLong(timestamp.group(1)) * 60 + Long.parseLong(timestamp.group(2));
                String fraction = timestamp.group(3);
                long milliseconds = fraction == null ? 0 : Long.parseLong((fraction + "00").substring(0, 3));
                timestamps.add(seconds * 1000 + milliseconds);
                start = timestamp.end();
            }
            String lineText = WORD_TAG.matcher(value.substring(start)).replaceAll("").trim();
            for (long time : timestamps) {
                timed.add(new LyricLine(time, lineText));
            }
            if (!lineText.isEmpty() || timestamps.isEmpty()) {
                plain.append(lineText).append('\n');
            }
        }
        List<LyricLine> shifted = new ArrayList<>(timed.size());
        for (LyricLine lyric : timed) {
            shifted.add(new LyricLine(Math.max(0, lyric.timeMs() - offsetMs), lyric.text()));
        }
        shifted.sort(Comparator.comparingLong(LyricLine::timeMs));
        return new Lyrics(plain.toString().trim(), Collections.unmodifiableList(shifted));
    }

    private String readMp3Lyrics(Uri uri) {
        try (InputStream source = resolver.openInputStream(uri)) {
            return source == null ? null : readId3Lyrics(new DataInputStream(source));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    static String readId3Lyrics(DataInputStream input) throws IOException {
        byte[] header = new byte[10];
        input.readFully(header);
        int version = header[3] & 255;
        if (header[0] != 'I' || header[1] != 'D' || header[2] != '3' || version < 2 || version > 4) {
            return null;
        }
        int size = syncSafeInt(header, 6);
        if (size <= 0 || size > MAX_ID3_TAG || (version == 2 && (header[5] & 0x40) != 0)) {
            return null;
        }
        byte[] tag = new byte[size];
        input.readFully(tag);
        boolean unsynchronized = (header[5] & 0x80) != 0;
        if (version < 4 && unsynchronized) {
            tag = resynchronize(tag);
        }
        int start = 0;
        if (version >= 3 && (header[5] & 0x40) != 0 && tag.length >= 4) {
            int extra = version == 4 ? syncSafeInt(tag, 0) : intFromBytes(tag, 0, 4);
            if (extra < 0 || extra > tag.length) {
                return null;
            }
            start = version == 4 ? extra : 4 + extra;
        }
        int frameHeader = version == 2 ? 6 : 10;
        for (int position = start; position <= tag.length - frameHeader; ) {
            int idLength = version == 2 ? 3 : 4;
            String id = new String(tag, position, idLength, StandardCharsets.ISO_8859_1);
            int frameSize = version == 4 ? syncSafeInt(tag, position + idLength)
                    : intFromBytes(tag, position + idLength, idLength);
            int payload = position + frameHeader;
            if (frameSize <= 0 || frameSize > tag.length - payload) {
                break;
            }
            int flags = version == 2 ? 0 : tag[position + 9] & 255;
            if ((id.equals("USLT") || id.equals("ULT")) && frameSize <= MAX_LYRIC_BYTES
                    && (flags & (version == 4 ? 0x4d : 0xe0)) == 0) {
                byte[] lyrics = Arrays.copyOfRange(tag, payload, payload + frameSize);
                if (version == 4 && (unsynchronized || (flags & 0x02) != 0)) {
                    lyrics = resynchronize(lyrics);
                }
                String text = decodeId3LyricFrame(lyrics);
                if (text != null && !text.isEmpty()) {
                    return text;
                }
            }
            position = payload + frameSize;
        }
        return null;
    }

    private static int syncSafeInt(byte[] bytes, int position) {
        int result = 0;
        for (int i = position; i < position + 4; i++) {
            if ((bytes[i] & 0x80) != 0) {
                return -1;
            }
            result = (result << 7) | bytes[i];
        }
        return result;
    }

    private static int intFromBytes(byte[] bytes, int position, int count) {
        int result = 0;
        for (int i = position; i < position + count; i++) {
            result = (result << 8) | (bytes[i] & 255);
        }
        return result;
    }

    private static byte[] resynchronize(byte[] data) {
        ByteArrayOutputStream output = new ByteArrayOutputStream(data.length);
        for (int i = 0; i < data.length; i++) {
            output.write(data[i]);
            if ((data[i] & 255) == 255 && i + 1 < data.length && data[i + 1] == 0) {
                i++;
            }
        }
        return output.toByteArray();
    }

    private static String decodeId3LyricFrame(byte[] frame) {
        if (frame.length < 5) {
            return null;
        }
        int encoding = frame[0] & 255;
        Charset charset;
        switch (encoding) {
            case 0 -> charset = StandardCharsets.ISO_8859_1;
            case 1 -> charset = StandardCharsets.UTF_16;
            case 2 -> charset = StandardCharsets.UTF_16BE;
            case 3 -> charset = StandardCharsets.UTF_8;
            default -> { return null; }
        }
        int stride = encoding == 1 || encoding == 2 ? 2 : 1;
        // The descriptor follows the encoding byte and three-byte language code.
        for (int i = 4; i + stride <= frame.length; i += stride) {
            if (frame[i] == 0 && (stride == 1 || frame[i + 1] == 0)) {
                int text = i + stride;
                if (encoding == 1 && text + 1 < frame.length && (frame[text] & 255) != 255
                        && (frame[text] & 255) != 254 && (frame[4] & 255) == 255 && (frame[5] & 255) == 254) {
                    charset = StandardCharsets.UTF_16LE;
                }
                return new String(frame, text, frame.length - text, charset).trim();
            }
        }
        return null;
    }

    public record Lyrics(String plainText, List<LyricLine> lines) { }

    public record LyricLine(long timeMs, String text) { }

    private record DocumentEntry(Uri uri, String name, String mime) { }
}
