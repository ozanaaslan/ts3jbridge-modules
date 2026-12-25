package com.github.ozanaaslan.ts3jbridge.whiteboard;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

/**
 * What is on a board. Messages, also to the page and in the file:
 * <pre>
 *   E          elements, one per line: id, version, nonce, id of the one below, JSON
 *   F          a picture: id, type, data URL
 * </pre>
 * with tabs in between; JSON contains neither tabs nor line ends. As in Excalidraw the higher version of an
 * element wins, and with the same version the lower nonce, so everybody ends up with the same.
 */
final class Board {

    private static final Pattern ID = Pattern.compile("[\\w-]{1,64}");
    private static final int MOST_ELEMENTS = 20_000;
    private static final int LARGEST_ELEMENT = 2 << 20;
    private static final long MOST_TEXT = 48L << 20;
    private static final int MOST_PICTURES = 200;
    private static final int LARGEST_PICTURE = 8 << 20;
    private static final int PART = 1 << 20;

    private record Item(String id, long version, long nonce, String below, String json) {
        String line() {
            return id + "\t" + version + "\t" + nonce + "\t" + below + "\t" + json;
        }

        boolean wins(Item other) {
            return other == null || version > other.version || version == other.version && nonce < other.nonce;
        }
    }

    private final Map<String, Item> items = new LinkedHashMap<>();
    private final Map<String, String> pictures = new LinkedHashMap<>();
    private long text;

    /**
     * Takes over what is newer.
     *
     * @param older gets the lines that are newer here than what came, for the sender; may be null
     * @return the message with what was new, or null if nothing was
     */
    String merge(List<String> lines, List<String> older) {
        StringBuilder news = new StringBuilder("E");
        for (String line : lines) {
            Item item = item(line);
            if (item == null) {
                continue;
            }
            Item mine = items.get(item.id);
            if (item.wins(mine)) {
                long size = text + item.json.length() - (mine == null ? 0 : mine.json.length());
                if (size > MOST_TEXT || mine == null && items.size() >= MOST_ELEMENTS) {
                    continue; // full
                }
                text = size;
                items.put(item.id, item);
                news.append('\n').append(line);
            } else if (older != null && mine.wins(item)) {
                older.add(mine.line());
            }
        }
        return news.length() > 1 ? news.toString() : null;
    }

    private static Item item(String line) {
        String[] p = line.split("\t", -1);
        if (p.length != 5 || !ID.matcher(p[0]).matches() || !(p[3].isEmpty() || ID.matcher(p[3]).matches())
                || !p[1].matches("\\d{1,10}") || !p[2].matches("-?\\d{1,10}") || p[4].length() > LARGEST_ELEMENT || !p[4].startsWith("{")) {
            return null;
        }
        return new Item(p[0], Long.parseLong(p[1]), Long.parseLong(p[2]), p[3], p[4]);
    }

    /** @return the message to pass on, or null if it is known already or not a proper picture */
    String picture(String line) {
        String[] p = line.split("\t", -1);
        if (p.length != 3 || !ID.matcher(p[0]).matches() || pictures.containsKey(p[0]) || pictures.size() >= MOST_PICTURES) {
            return null;
        }
        boolean jpeg = p[1].equals("image/jpeg");
        String head = "data:" + p[1] + ";base64,";
        if (!jpeg && !p[1].equals("image/png") || !p[2].startsWith(head) || p[2].length() > LARGEST_PICTURE * 4L / 3) {
            return null;
        }
        try {
            byte[] clean = again(Base64.getDecoder().decode(p[2].substring(head.length())), jpeg);
            String message = "F\n" + p[0] + "\t" + p[1] + "\t" + head + Base64.getEncoder().encodeToString(clean);
            pictures.put(p[0], message);
            return message;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Reads and writes the picture with Java, so that nothing made to attack the old browser gets there. */
    private static byte[] again(byte[] data, boolean jpeg) throws IOException {
        Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName(jpeg ? "jpeg" : "png");
        ImageReader reader = readers.next();
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(data))) {
            reader.setInput(in, true, true);
            if ((long) reader.getWidth(0) * reader.getHeight(0) > 25_000_000) {
                throw new IOException("too large");
            }
            BufferedImage image = reader.read(0);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!ImageIO.write(image, jpeg ? "jpeg" : "png", out)) {
                throw new IOException("cannot write it");
            }
            return out.toByteArray();
        } finally {
            reader.dispose();
        }
    }

    /** Everything, as messages. */
    List<String> all() {
        List<String> parts = new ArrayList<>(pictures.values());
        StringBuilder s = new StringBuilder("E");
        for (Item i : items.values()) {
            s.append('\n').append(i.line());
            if (s.length() > PART) {
                parts.add(s.toString());
                s = new StringBuilder("E");
            }
        }
        if (s.length() > 1) {
            parts.add(s.toString());
        }
        return parts;
    }

    // ---- file

    static Board load(Path file) throws IOException {
        Board b = new Board();
        if (Files.exists(file)) {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.startsWith("F\t")) {
                    String[] p = line.split("\t", -1);
                    if (p.length == 4) {
                        b.pictures.put(p[1], "F\n" + line.substring(2));
                    }
                } else {
                    b.merge(List.of(line), null);
                }
            }
        }
        return b;
    }

    void save(Path file) throws IOException {
        List<String> lines = new ArrayList<>();
        pictures.values().forEach(p -> lines.add(p.replace('\n', '\t')));
        items.values().forEach(i -> lines.add(i.line()));
        Files.createDirectories(file.getParent());
        Path fresh = file.resolveSibling(file.getFileName() + ".new");
        Files.write(fresh, lines, StandardCharsets.UTF_8);
        Files.move(fresh, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
