// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class MusicImportTest {
    @Test public void plainLyricsPreserveVerses() {
        MusicImport.Lyrics lyrics = MusicImport.parseLyrics("Prima riga\r\n\r\nSeconda riga\r\n");

        assertEquals("Prima riga\n\nSeconda riga", lyrics.plainText());
        assertTrue(lyrics.lines().isEmpty());
    }

    @Test public void lrcSortsRepeatedCuesAndAppliesPositiveOffset() {
        MusicImport.Lyrics lyrics = MusicImport.parseLyrics("""
                [ti:Sintetico]
                [00:04.25][00:13.9]La città
                [00:08.001]<00:08.001>Verso <00:08.5>due
                [00:22]
                [offset:+250]
                """);

        assertEquals("La città\nVerso due", lyrics.plainText());
        assertEquals(4, lyrics.lines().size());
        assertEquals(new MusicImport.LyricLine(4_000, "La città"), lyrics.lines().get(0));
        assertEquals(new MusicImport.LyricLine(7_751, "Verso due"), lyrics.lines().get(1));
        assertEquals(new MusicImport.LyricLine(13_650, "La città"), lyrics.lines().get(2));
        assertEquals(new MusicImport.LyricLine(21_750, ""), lyrics.lines().get(3));
    }

    @Test public void lrcNegativeOffsetDelaysLyrics() {
        MusicImport.Lyrics result = MusicImport.parseLyrics("[offset:-600]\n[00:00.15]Inizia");

        assertEquals(new MusicImport.LyricLine(750, "Inizia"), result.lines().get(0));
    }

    @Test public void extractsUtf8LyricsFromMp3Id3Frame() throws IOException {
        String text = "È un testo di prova";
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        byte frameSize = (byte) (5 + body.length);
        ByteArrayOutputStream tag = new ByteArrayOutputStream();
        tag.write(new byte[]{'I', 'D', '3', 4, 0, 0, 0, 0, 0, (byte) (10 + frameSize)});
        tag.write(new byte[]{'U', 'S', 'L', 'T', 0, 0, 0, frameSize, 0, 0});
        tag.write(new byte[]{3, 'i', 't', 'a', 0});
        tag.write(body);

        assertEquals(text, read(tag.toByteArray()));
    }

    @Test public void malformedTagSizeIsRejectedWithoutAllocation() throws IOException {
        assertNull(read(new byte[]{'I', 'D', '3', 4, 0, 0, 0, 0, 0, (byte) 0x80}));
    }

    private static String read(byte[] tag) throws IOException {
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(tag))) {
            return MusicImport.readId3Lyrics(input);
        }
    }
}
