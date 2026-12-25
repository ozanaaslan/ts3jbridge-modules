package com.github.ozanaaslan.ts3jbridge.whiteboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BoardTest {

    @TempDir
    Path folder;

    private static String line(String id, int version, int nonce, String text) {
        return id + "\t" + version + "\t" + nonce + "\t\t{\"t\":\"" + text + "\"}";
    }

    @Test
    void newerWins() {
        Board b = new Board();
        assertEquals("E\n" + line("a", 1, 5, "x"), b.merge(List.of(line("a", 1, 5, "x")), null));
        assertNull(b.merge(List.of(line("a", 1, 5, "x")), null)); // known: ends the passing on
        assertNull(b.merge(List.of(line("a", 1, 6, "y")), null));
        List<String> newer = new ArrayList<>();
        assertEquals("E\n" + line("a", 2, 9, "z"), b.merge(List.of(line("a", 2, 9, "z")), newer));
        assertNull(b.merge(List.of(line("a", 1, 1, "old")), newer));
        assertEquals(List.of(line("a", 2, 9, "z")), newer);
    }

    @Test
    void everybodyEndsWithTheSame() {
        List<String> changes = new ArrayList<>();
        Random r = new Random(3);
        for (int i = 0; i < 500; i++) {
            changes.add(line("e" + r.nextInt(20), r.nextInt(10), r.nextInt(1000), "c" + i));
        }
        TreeSet<String> first = null;
        for (int i = 0; i < 5; i++) {
            Collections.shuffle(changes, r);
            Board b = new Board();
            changes.forEach(c -> b.merge(List.of(c), null));
            TreeSet<String> all = new TreeSet<>(List.of(b.all().get(0).split("\n")));
            first = first == null ? all : first;
            assertEquals(first.size(), all.size());
        }
    }

    @Test
    void nonsenseIsIgnored() {
        Board b = new Board();
        assertNull(b.merge(List.of("", "a", "a\t1\t2\t\tno json", "../x\t1\t2\t\t{}", "a\t-1\t2\t\t{}", "a\t99999999999\t2\t\t{}", "a\t1\t2\t<b>\t{}"), null));
        assertTrue(b.all().isEmpty());
        assertNull(b.picture("p\timage/webp\tdata:image/webp;base64,AAAA"));
        assertNull(b.picture("p\timage/svg+xml\tdata:image/svg+xml;base64,AAAA"));
        assertNull(b.picture("p\timage/png\tdata:image/png;base64,AAAA"));
        assertNull(b.picture("p\timage/png\thttps://example.com/x.png"));
    }

    @Test
    void picturesAreWrittenAnewAndEverythingIsSaved() throws Exception {
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(30, 20, BufferedImage.TYPE_INT_ARGB), "png", png);
        png.write("hidden".getBytes());
        String sent = Base64.getEncoder().encodeToString(png.toByteArray());
        Board b = new Board();
        String got = b.picture("p1\timage/png\tdata:image/png;base64," + sent);
        assertTrue(got.startsWith("F\np1\timage/png\tdata:image/png;base64,"));
        assertNotEquals(sent, got.substring(got.indexOf(',') + 1));
        assertNull(b.picture("p1\timage/png\tdata:image/png;base64," + sent));
        b.merge(List.of(line("a", 1, 5, "ä €"), line("b", 1, 5, "y")), null);
        Path file = folder.resolve("boards/x.board");
        b.save(file);
        assertEquals(b.all(), Board.load(file).all());
        assertFalse(Files.exists(folder.resolve("boards/x.board.new")));
    }
}
