// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import android.content.Context;
import android.net.Uri;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.JsonWriter;
import android.util.Log;
import android.util.MalformedJsonException;

import androidx.core.content.FileProvider;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class UsbMusicImport {
    private static final String LOG_TAG = "EvoMusicaUsb";
    private static final String READY = "ready.json";
    private static final int MAX_FILES = 100;
    private static final int MAX_MANIFEST_BYTES = 64 * 1024;
    private static final long MAX_BYTES = 512L * 1024 * 1024;
    private static final Pattern BATCH_ID = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern UNSAFE_NAME = Pattern.compile("[<>:\"/\\\\|?*\\p{Cc}\\u202A-\\u202E\\u2066-\\u2069]");
    private static final Pattern RESERVED_NAME = Pattern.compile("(?i)(CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³])");
    private static final Pattern INTEGER = Pattern.compile("[0-9]{1,10}");
    private static final Object IMPORT_LOCK = new Object();

    private final Context context;
    private final MusicImport importer;

    public UsbMusicImport(Context context, MusicImport importer) {
        this.context = context.getApplicationContext();
        this.importer = importer;
    }

    public int importReadyBatches() throws IOException {
        synchronized (IMPORT_LOCK) {
            Path files = context.getFilesDir().toPath();
            Path inbox = ensureDirectory(files.resolve("usb-inbox"));
            Path audio = ensureDirectory(files.resolve("usb-audio"));
            // Recover a promoted batch before considering new arrivals with the same ID.
            int imported = importFrom(audio, inbox, audio, true);
            return imported + importFrom(inbox, inbox, audio, false);
        }
    }

    private int importFrom(Path root, Path inbox, Path audio, boolean promoted) throws IOException {
        int imported = 0;
        try (DirectoryStream<Path> batches = Files.newDirectoryStream(root)) {
            for (Path batch : batches) {
                String id = batch.getFileName().toString();
                if (!BATCH_ID.matcher(id).matches()) {
                    continue;
                }
                Path receipt = inbox.resolve(id + ".result");
                if (Files.exists(receipt, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                if (!promoted && (Files.exists(audio.resolve(id), LinkOption.NOFOLLOW_LINKS)
                        || isPendingDirectory(batch))) {
                    continue;
                }
                imported += importBatch(batch, audio.resolve(id), receipt, id, promoted);
            }
        }
        return imported;
    }

    private static boolean isPendingDirectory(Path batch) {
        return Files.isDirectory(batch, LinkOption.NOFOLLOW_LINKS)
                && Files.notExists(batch.resolve(READY), LinkOption.NOFOLLOW_LINKS);
    }

    private int importBatch(Path batch, Path destination, Path receipt, String id, boolean promoted) {
        try {
            List<AudioFile> files = verify(batch);
            if (!promoted) {
                Files.move(batch, destination, StandardCopyOption.ATOMIC_MOVE);
            }
            Map<String, Uri> uris = new LinkedHashMap<>();
            for (AudioFile file : files) {
                Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".usbfiles",
                        destination.resolve(file.name()).toFile());
                uris.put(file.name(), uri);
            }
            importer.importVerifiedMp3Batch(uris);
            writeReceipt(receipt, id, "ok", files.size(), null);
            return files.size();
        } catch (InvalidBatch invalid) {
            try {
                writeReceipt(receipt, id, "error", 0, invalid.getMessage());
            } catch (IOException error) {
                Log.w(LOG_TAG, "Could not write result for a rejected USB batch", error);
            }
        } catch (IOException | RuntimeException error) {
            // Leave no terminal receipt on a transient file or database failure. A later import can resume.
            Log.w(LOG_TAG, "Could not complete USB batch " + id, error);
        }
        return 0;
    }

    private static List<AudioFile> verify(Path batch) throws IOException {
        if (!Files.isDirectory(batch, LinkOption.NOFOLLOW_LINKS)) {
            throw new InvalidBatch("Cartella del lotto USB non valida.");
        }
        List<AudioFile> files = readManifest(batch.resolve(READY));
        Map<String, AudioFile> pending = new LinkedHashMap<>();
        for (AudioFile file : files) {
            pending.put(file.name(), file);
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(batch)) {
            for (Path path : entries) {
                String name = path.getFileName().toString();
                if (name.equals(READY)) {
                    continue;
                }
                AudioFile file = pending.remove(name);
                if (file == null) {
                    throw new InvalidBatch("La cartella USB contiene file non elencati.");
                }
                verifyAudioFile(path, file);
            }
        }
        if (!pending.isEmpty()) {
            throw new InvalidBatch("Mancano file elencati nel manifesto USB.");
        }
        return files;
    }

    private static List<AudioFile> readManifest(Path manifest) throws IOException {
        long length = regularFileSize(manifest);
        if (length == 0 || length > MAX_MANIFEST_BYTES) {
            throw new InvalidBatch("Dimensioni del manifesto USB non valide.");
        }
        byte[] bytes = new byte[MAX_MANIFEST_BYTES + 1];
        int count = 0;
        try (InputStream input = openRead(manifest)) {
            while (count < bytes.length) {
                int read = input.read(bytes, count, bytes.length - count);
                if (read == -1) break;
                count += read;
            }
        }
        if (count != length) {
            throw new InvalidBatch("Il manifesto USB è cambiato durante la lettura.");
        }
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, 0, count)).toString();
            return parseManifest(text);
        } catch (CharacterCodingException | MalformedJsonException | EOFException | IllegalStateException error) {
            throw new InvalidBatch("Il manifesto USB non contiene JSON UTF-8 valido.");
        }
    }

    private static List<AudioFile> parseManifest(String text) throws IOException {
        try (JsonReader json = new JsonReader(new StringReader(text))) {
            json.setLenient(false);
            long schema = -1;
            List<AudioFile> files = null;
            Set<String> fields = new HashSet<>();
            json.beginObject();
            while (json.hasNext()) {
                String field = readField(json, fields);
                switch (field) {
                    case "schema" -> schema = readInteger(json);
                    case "files" -> files = readFiles(json);
                    default -> throw new InvalidBatch("Campo sconosciuto nel manifesto USB.");
                }
            }
            json.endObject();
            if (schema != 1 || files == null || files.isEmpty() || json.peek() != JsonToken.END_DOCUMENT) {
                throw new InvalidBatch("Il manifesto USB è incompleto o non supportato.");
            }
            return files;
        }
    }

    private static List<AudioFile> readFiles(JsonReader json) throws IOException {
        Set<String> normalizedNames = new HashSet<>();
        List<AudioFile> files = new ArrayList<>();
        long totalSize = 0;
        json.beginArray();
        while (json.hasNext()) {
            if (files.size() == MAX_FILES) {
                throw new InvalidBatch("Il lotto USB supera 100 brani.");
            }
            AudioFile file = readFile(json);
            String normalized = Normalizer.normalize(file.name(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
            if (!normalizedNames.add(normalized)) {
                throw new InvalidBatch("Il manifesto USB contiene nomi di file duplicati.");
            }
            if (file.size() > MAX_BYTES - totalSize) {
                throw new InvalidBatch("Il lotto USB supera 512 MiB.");
            }
            totalSize += file.size();
            files.add(file);
        }
        json.endArray();
        return files;
    }

    private static AudioFile readFile(JsonReader json) throws IOException {
        String name = null;
        String sha256 = null;
        long size = 0;
        Set<String> fields = new HashSet<>();
        json.beginObject();
        while (json.hasNext()) {
            String field = readField(json, fields);
            switch (field) {
                case "name" -> name = readString(json);
                case "size" -> size = readInteger(json);
                case "sha256" -> sha256 = readString(json);
                default -> throw new InvalidBatch("Campo sconosciuto per un file USB.");
            }
        }
        json.endObject();
        if (name == null || !safeName(name) || size <= 0 || sha256 == null || !SHA256.matcher(sha256).matches()) {
            throw new InvalidBatch("Dati non validi per un file MP3 nel manifesto USB.");
        }
        return new AudioFile(name, size, sha256);
    }

    private static String readField(JsonReader json, Set<String> fields) throws IOException {
        String field = json.nextName();
        if (!fields.add(field)) {
            throw new InvalidBatch("Il manifesto USB contiene campi duplicati.");
        }
        return field;
    }

    private static long readInteger(JsonReader json) throws IOException {
        if (json.peek() != JsonToken.NUMBER) {
            throw new InvalidBatch("Numero non valido nel manifesto USB.");
        }
        String value = json.nextString();
        if (!INTEGER.matcher(value).matches()) {
            throw new InvalidBatch("Numero non valido nel manifesto USB.");
        }
        return Long.parseLong(value);
    }

    private static String readString(JsonReader json) throws IOException {
        if (json.peek() != JsonToken.STRING) {
            throw new InvalidBatch("Testo non valido nel manifesto USB.");
        }
        return json.nextString();
    }

    private static boolean safeName(String name) {
        if (name.length() <= 4 || !name.equals(name.trim()) || !StandardCharsets.UTF_8.newEncoder().canEncode(name)
                || !name.toLowerCase(Locale.ROOT).endsWith(".mp3")
                || name.getBytes(StandardCharsets.UTF_8).length > 240 || UNSAFE_NAME.matcher(name).find()) {
            return false;
        }
        String base = name.substring(0, name.indexOf('.')).trim();
        return !base.isEmpty() && !RESERVED_NAME.matcher(base).matches();
    }

    private static void verifyAudioFile(Path path, AudioFile file) throws IOException {
        if (regularFileSize(path) != file.size()) {
            throw new InvalidBatch("La dimensione di un MP3 non corrisponde al manifesto USB.");
        }
        MessageDigest digest = sha256();
        long size = 0;
        byte[] buffer = new byte[64 * 1024];
        try (InputStream input = openRead(path)) {
            int count;
            while ((count = input.read(buffer)) != -1) {
                size += count;
                if (size > file.size()) {
                    throw new InvalidBatch("La dimensione di un MP3 è cambiata durante la verifica USB.");
                }
                digest.update(buffer, 0, count);
            }
        }
        if (size != file.size() || !file.sha256().equals(hex(digest.digest()))) {
            throw new InvalidBatch("La verifica SHA-256 di un MP3 non è riuscita.");
        }
    }

    private static long regularFileSize(Path path) throws IOException {
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (attributes.isRegularFile()) {
                return attributes.size();
            }
        } catch (NoSuchFileException missing) {
            throw new InvalidBatch("Manca un file previsto nel lotto USB.");
        }
        throw new InvalidBatch("Il lotto USB contiene un collegamento o un file non regolare.");
    }

    private static InputStream openRead(Path path) throws IOException {
        return Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new AssertionError(unavailable);
        }
    }

    private static String hex(byte[] bytes) {
        char[] result = new char[bytes.length * 2];
        String digits = "0123456789abcdef";
        for (int i = 0; i < bytes.length; i++) {
            result[2 * i] = digits.charAt((bytes[i] & 255) >>> 4);
            result[2 * i + 1] = digits.charAt(bytes[i] & 15);
        }
        return new String(result);
    }

    private static Path ensureDirectory(Path path) throws IOException {
        Files.createDirectories(path);
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Cartella USB privata non valida.");
        }
        return path;
    }

    private static void writeReceipt(Path receipt, String id, String status, int imported, String message)
            throws IOException {
        if (Files.exists(receipt, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Path temporary = Files.createTempFile(receipt.getParent(), ".usb-result-", ".tmp");
        try {
            try (Writer output = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8);
                 JsonWriter json = new JsonWriter(output)) {
                json.beginObject().name("status").value(status).name("imported").value(imported)
                        .name("batch").value(id);
                if (message != null) {
                    json.name("message").value(message);
                }
                json.endObject();
            }
            Files.move(temporary, receipt, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private record AudioFile(String name, long size, String sha256) { }

    private static final class InvalidBatch extends IOException {
        InvalidBatch(String message) {
            super(message);
        }
    }
}
