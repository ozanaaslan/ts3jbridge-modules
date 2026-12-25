package com.github.ozanaaslan.ts3jbridge.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GifsTest {

    @TempDir
    Path dir;

    private static String read(String text) {
        return Gifs.link(text).map(l -> l.name() + "/" + l.id()).orElse("none");
    }

    @Test
    void onlyLinksOfGifsAreTaken() {
        assertEquals("happy-cat/JIX9t2j0ZTN9S", read("https://giphy.com/gifs/happy-cat-JIX9t2j0ZTN9S"));
        assertEquals("/JIX9t2j0ZTN9S", read(" https://giphy.com/gifs/JIX9t2j0ZTN9S \n"));
        assertEquals("happy-cat/JIX9t2j0ZTN9S", read("[URL]https://giphy.com/stickers/Happy-Cat-JIX9t2j0ZTN9S?x=1[/URL]"));
        assertEquals("/JIX9t2j0ZTN9S", read("https://media2.giphy.com/media/v1.Y2lkPTc5MGI3NjEx_a-b/JIX9t2j0ZTN9S/giphy.gif?cid=1&ct=g"));
        assertEquals("/JIX9t2j0ZTN9S", read("https://media.giphy.com/media/JIX9t2j0ZTN9S/200w.webp"));
        assertEquals("/JIX9t2j0ZTN9S", read("https://i.giphy.com/JIX9t2j0ZTN9S.gif"));
        for (String other : List.of("look https://giphy.com/gifs/JIX9t2j0ZTN9S", "https://giphy.com/search/happy-cat", "https://giphy.com.evil.org/gifs/JIX9t2j0ZTN9S",
                "https://evil.org/https://giphy.com/gifs/JIX9t2j0ZTN9S", "file:///media.giphy.com/media/JIX9t2j0ZTN9S/giphy.gif", "https://media.giphy.com/media/../../JIX9t2j0ZTN9S/giphy.gif", "")) {
            assertEquals("none", read(other), other);
        }
        assertEquals("https://giphy.com/search/happy-cat", Gifs.search(" happy  cat "));
        assertEquals("https://giphy.com/search/%C3%A4%26b-c", Gifs.search("\u00e4&b/c"));
        assertEquals("https://giphy.com", Gifs.search(" "));
    }

    @Test
    void theyAreLoadedOnceAndRemembered() throws Exception {
        ByteArrayOutputStream gif = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB), "gif", gif);
        List<String> asked = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", e -> {
            String path = e.getRequestURI().getPath();
            asked.add(path);
            byte[] all = path.contains("fakefake") ? "<html>".getBytes() : gif.toByteArray();
            boolean there = path.contains("fakefake") || path.contains("small") || path.contains("large") && path.endsWith("giphy.gif");
            e.sendResponseHeaders(there ? 200 : 404, there ? all.length : -1);
            if (there) {
                e.getResponseBody().write(all);
            }
            e.close();
        });
        server.start();
        try {
            Gifs gifs = new Gifs(dir.resolve("gifs"), "http://127.0.0.1:" + server.getAddress().getPort());
            assertEquals(List.of(), gifs.all());
            Path small = gifs.get(new Gifs.Link("small1", "happy-cat"), "");
            assertEquals("happy-cat-small1.gif", small.getFileName().toString());
            Files.setLastModifiedTime(small, java.nio.file.attribute.FileTime.fromMillis(1000));
            Path large = gifs.get(new Gifs.Link("large1", ""), "Sad / Dog");
            assertEquals("sad-dog-large1.gif", large.getFileName().toString());
            assertEquals(List.of(large, small), gifs.all());
            int before = asked.size();
            Files.setLastModifiedTime(large, java.nio.file.attribute.FileTime.fromMillis(2000));
            assertEquals(small, gifs.get(new Gifs.Link("small1", ""), "")); // from here, and in front again
            assertEquals(before, asked.size());
            assertEquals(List.of(small, large), gifs.all());
            assertThrows(IOException.class, () -> gifs.get(new Gifs.Link("missing", ""), ""));
            assertThrows(IOException.class, () -> gifs.get(new Gifs.Link("fakefake", ""), ""));
            gifs.forget("../" + large.getFileName());
            assertEquals(2, gifs.all().size());
            gifs.forget(large.getFileName().toString());
            assertTrue(gifs.find(large.getFileName().toString()).isEmpty());
            for (int i = 0; i < 65; i++) {
                gifs.get(new Gifs.Link("small" + (100 + i), ""), "");
            }
            assertEquals(60, gifs.all().size());
            try (var files = Files.list(dir.resolve("gifs"))) {
                assertEquals(60, files.count()); // nothing half
            }
        } finally {
            server.stop(0);
        }
    }
}
