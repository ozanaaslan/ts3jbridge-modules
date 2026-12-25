package com.github.ozanaaslan.ts3jbridge.chat;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * GIFs from giphy.com by their links, and those that the user has already sent. Searching happens on the website, so
 * that nobody needs a key. Only the sender loads something from there, and only from the addresses made here.
 */
final class Gifs {

    /** @param name words for the file, may be empty */
    record Link(String id, String name) {}

    private static final int MOST = 60;
    private static final int LARGEST = 20_000_000;
    private static final Pattern PAGE = Pattern.compile("https?://(?:www\\.)?giphy\\.com/(?:gifs|stickers|clips|embed)/(?:[^/?#\\s]+/)*?(?:([^/?#\\s]*)-)?([A-Za-z0-9]{6,40})/?(?:[?#]\\S*)?");
    private static final Pattern FILE = Pattern.compile("https?://(?:media\\d*|i)\\.giphy\\.com/(?:media/)?(?:v1\\.[^/?#\\s]+/)?([A-Za-z0-9]{6,40})(?:/[\\w.-]+|\\.(?:gif|webp|mp4))(?:\\?\\S*)?");

    private final Path folder;
    private final String host;

    Gifs(Path folder, String host) {
        this.folder = folder;
        this.host = host;
    }

    /** If the text is nothing but the link of a GIF. */
    static Optional<Link> link(String text) {
        String t = text.strip().replaceFirst("(?i)^\\[url](.*)\\[/url]$", "$1");
        Matcher m = PAGE.matcher(t);
        if (m.matches()) {
            return Optional.of(new Link(m.group(2), words(m.group(1) == null ? "" : m.group(1))));
        }
        m = FILE.matcher(t);
        return m.matches() ? Optional.of(new Link(m.group(1), "")) : Optional.empty();
    }

    static String search(String words) {
        String w = words.strip().replaceAll("[\\s/]+", "-");
        return w.isEmpty() ? "https://giphy.com" : "https://giphy.com/search/" + java.net.URLEncoder.encode(w, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String words(String s) {
        String w = s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", "-").replaceAll("^-|-$", "");
        return w.length() > 60 ? w.substring(0, 60) : w;
    }

    /**
     * Loads it, unless it is already here. Takes a while.
     *
     * @param searched what the user looked for, a name if the link has none
     */
    Path get(Link link, String searched) throws IOException {
        Files.createDirectories(folder);
        for (Path p : all()) {
            if (p.getFileName().toString().endsWith("-" + link.id() + ".gif")) {
                return used(p);
            }
        }
        String name = !link.name().isEmpty() ? link.name() : words(searched).isEmpty() ? "gif" : words(searched);
        Path part = Files.createTempFile(folder, "new-", ".part");
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()) {
            if (!load(http, "/media/" + link.id() + "/giphy-downsized.gif", part) && !load(http, "/media/" + link.id() + "/giphy.gif", part)) {
                throw new IOException("Giphy does not have this GIF");
            }
            Media.show(part, Media.Kind.GIF, folder);
            Path file = Files.move(part, folder.resolve(name + "-" + link.id() + ".gif"), StandardCopyOption.REPLACE_EXISTING);
            tidy();
            return file;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        } finally {
            Files.deleteIfExists(part);
        }
    }

    private boolean load(HttpClient http, String path, Path to) throws IOException, InterruptedException {
        HttpResponse<InputStream> r = http.send(HttpRequest.newBuilder(URI.create(host + path)).timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = r.body()) {
            if (r.statusCode() != 200) {
                return false;
            }
            byte[] all = in.readNBytes(LARGEST + 1);
            if (all.length > LARGEST) {
                throw new IOException("The GIF is too large");
            }
            Files.write(to, all);
            return true;
        }
    }

    /** The newest first. */
    List<Path> all() {
        if (!Files.isDirectory(folder)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(folder)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".gif")).sorted(Comparator.comparingLong((Path p) -> p.toFile().lastModified()).reversed()).toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /** One of {@link #all} by its file name. */
    Optional<Path> find(String name) {
        return all().stream().filter(p -> p.getFileName().toString().equals(name)).findFirst();
    }

    Path used(Path file) throws IOException {
        return Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
    }

    void forget(String name) throws IOException {
        Optional<Path> p = find(name);
        if (p.isPresent()) {
            Files.deleteIfExists(p.get());
        }
    }

    private void tidy() throws IOException {
        for (Path p : all().stream().skip(MOST).toList()) {
            Files.deleteIfExists(p);
        }
    }
}
