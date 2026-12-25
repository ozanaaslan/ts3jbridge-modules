package com.github.ozanaaslan.ts3jbridge.chat;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.Locale;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

/**
 * Gets pictures and sounds ready for the page. The browser of the client is from 2020, so it does not get to see
 * pictures from strangers as they are: they are read with Java and written anew. GIFs are only looked at, because
 * writing them anew would spoil them.
 */
final class Media {

    enum Kind {
        PICTURE,
        GIF,
        SOUND,
        FILE;

        String word() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private static final long MOST_PIXELS = 60_000_000;
    private static final int WIDE = 1600;
    private static final int SMALL_WIDE = 840; // twice what the page shows, for screens with small pixels
    private static final int SMALL_HIGH = 520;

    private Media() {}

    /** What it seems to be, from the name alone. */
    static Kind kind(String name) {
        return switch (name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT)) {
            case "png", "jpg", "jpeg", "bmp" -> Kind.PICTURE;
            case "gif" -> Kind.GIF;
            case "mp3", "wav", "ogg", "oga", "opus", "flac" -> Kind.SOUND;
            default -> Kind.FILE;
        };
    }

    /**
     * The file for the page, a new one in this folder or the file itself.
     *
     * @throws IOException if it is not what its name says
     */
    static Path show(Path file, Kind kind, Path folder) throws IOException {
        return switch (kind) {
            case PICTURE -> picture(file, folder);
            case GIF -> {
                read(file, true);
                yield file;
            }
            case SOUND -> {
                sound(file);
                yield file;
            }
            case FILE -> throw new IOException("nothing to show");
        };
    }

    private static Path picture(Path file, Path folder) throws IOException {
        BufferedImage p = read(file, false);
        return write(scaled(p, Math.min(1, (double) WIDE / p.getWidth())), folder);
    }

    /**
     * For the list: a large picture needs many times the memory of what is seen of it.
     *
     * @param shown from {@link #show}
     */
    static Path small(Path shown, Kind kind, Path folder) throws IOException {
        if (kind != Kind.PICTURE) {
            return shown;
        }
        BufferedImage p = read(shown, false);
        double scale = Math.min((double) SMALL_WIDE / p.getWidth(), (double) SMALL_HIGH / p.getHeight());
        return scale >= 1 ? shown : write(scaled(p, scale), folder);
    }

    /** In halves, so that thin lines do not get lost. */
    private static BufferedImage scaled(BufferedImage p, double scale) {
        int w = Math.max(1, (int) Math.round(p.getWidth() * scale));
        int h = Math.max(1, (int) Math.round(p.getHeight() * scale));
        while (p.getWidth() > 2 * w && p.getHeight() > 2 * h) {
            p = scaled(p, (p.getWidth() + 1) / 2, (p.getHeight() + 1) / 2, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        }
        return scaled(p, w, h, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
    }

    private static BufferedImage scaled(BufferedImage p, int w, int h, Object how) {
        boolean clear = p.getColorModel().hasAlpha();
        BufferedImage out = new BufferedImage(w, h, clear ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, how);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.drawImage(p, 0, 0, w, h, null);
        g.dispose();
        return out;
    }

    private static Path write(BufferedImage out, Path folder) throws IOException {
        Path target = Files.createTempFile(folder, "shown-", ".png");
        ImageIO.write(out, "png", target.toFile());
        return target;
    }

    private static BufferedImage read(Path file, boolean gif) throws IOException {
        try (ImageInputStream in = ImageIO.createImageInputStream(file.toFile())) {
            Iterator<ImageReader> readers = in == null ? java.util.Collections.emptyIterator() : ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                throw new IOException("not a picture");
            }
            ImageReader reader = readers.next();
            try {
                if (gif != reader.getFormatName().equalsIgnoreCase("gif")) {
                    throw new IOException("another kind of picture than its name says");
                }
                reader.setInput(in, true, true);
                if ((long) reader.getWidth(0) * reader.getHeight(0) > MOST_PIXELS) {
                    throw new IOException("the picture is too large");
                }
                return reader.read(0);
            } catch (RuntimeException e) {
                throw new IOException("a damaged picture", e);
            } finally {
                reader.dispose();
            }
        }
    }

    private static void sound(Path file) throws IOException {
        byte[] start = new byte[12];
        try (InputStream in = Files.newInputStream(file)) {
            in.readNBytes(start, 0, start.length);
        }
        String s = new String(start, StandardCharsets.ISO_8859_1);
        boolean mp3 = s.startsWith("ID3") || (start[0] & 0xff) == 0xff && (start[1] & 0xe0) == 0xe0;
        if (!mp3 && !s.startsWith("OggS") && !s.startsWith("fLaC") && !(s.startsWith("RIFF") && s.endsWith("WAVE"))) {
            throw new IOException("not a sound");
        }
    }
}
