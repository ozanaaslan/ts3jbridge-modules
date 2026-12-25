package com.github.ozanaaslan.ts3jbridge.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MediaTest {

    @TempDir
    Path dir;

    @Test
    void picturesAreWrittenAnewAndOthersRefused() throws Exception {
        Path png = dir.resolve("a.png");
        ImageIO.write(new BufferedImage(3200, 100, BufferedImage.TYPE_INT_ARGB), "png", png.toFile());
        Path shown = Media.show(png, Media.kind("a.PNG"), dir);
        assertNotEquals(png, shown);
        assertEquals(1600, ImageIO.read(shown.toFile()).getWidth());
        Path gif = dir.resolve("a.gif");
        ImageIO.write(new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB), "gif", gif.toFile());
        BufferedImage tall = new BufferedImage(1000, 4000, BufferedImage.TYPE_INT_RGB);
        Path large = dir.resolve("tall.png");
        ImageIO.write(tall, "png", large.toFile());
        BufferedImage less = ImageIO.read(Media.small(large, Media.Kind.PICTURE, dir).toFile());
        assertEquals(130, less.getWidth()); // twice of what the page shows of it
        assertEquals(520, less.getHeight());
        Path tiny = dir.resolve("tiny.png");
        ImageIO.write(new BufferedImage(300, 200, BufferedImage.TYPE_INT_RGB), "png", tiny.toFile());
        assertEquals(tiny, Media.small(tiny, Media.Kind.PICTURE, dir));
        assertEquals(gif, Media.small(gif, Media.Kind.GIF, dir));
        assertEquals(gif, Media.show(gif, Media.kind("a.gif"), dir));
        assertThrows(IOException.class, () -> Media.show(png, Media.Kind.GIF, dir)); // another kind than it says
        assertThrows(IOException.class, () -> Media.show(gif, Media.Kind.PICTURE, dir));
        Path fake = Files.writeString(dir.resolve("x.mp3"), "<html>not a sound</html>");
        assertThrows(IOException.class, () -> Media.show(fake, Media.Kind.SOUND, dir));
        assertEquals(Media.Kind.FILE, Media.kind("photo.webp"));
        assertEquals(Media.Kind.PICTURE, Media.kind("a.b.jpg"));
    }

    @Test
    void json() {
        assertEquals("{\"a\":[1,true,\"x\\\"\\\\\\u000a\\u2028\"]}", Json.of(Map.of("a", List.of(1, true, "x\"\\\n\u2028"))));
    }
}
