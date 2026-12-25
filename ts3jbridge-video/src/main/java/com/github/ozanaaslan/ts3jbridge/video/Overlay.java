package com.github.ozanaaslan.ts3jbridge.video;

import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Shows the user where viewers point, on the real screen or window. Clicks go through it. The helper has the window, this
 * draws what is in it. Windows keeps it out of recordings; on Linux no program can ask for that, so the helper says whether
 * it is recorded. On Wayland it is a window of X11 as TeamSpeak itself, which the desktop shows above all others.
 */
final class Overlay implements AutoCloseable {

    private static final int EVERY = Tools.LINUX ? 33 : 16; // milliseconds; on Wayland every picture makes the desktop draw itself again

    private final Process process;
    private final Pointers pointers = new Pointers();
    private final Logger log;
    private volatile Rectangle picture; // where the shared thing is; only the size matters here
    private volatile boolean closed;

    interface Listener {
        /** @param recorded viewers see it in the picture */
        void works(boolean recorded);

        void failed();
    }

    static boolean supports(Source s) {
        return s.kind() != Source.Kind.CAMERA;
    }

    /** @param place where the desktop says that a screen is that was picked in its dialog; null if it does not */
    Overlay(Tools tools, Source source, String place, Logger log, Listener listener) throws IOException {
        this.log = log;
        boolean picked = source.id().startsWith(Cast.ASK);
        process = new ProcessBuilder(tools.helper.toString(), "overlay", picked ? "picked" : source.kind() == Source.Kind.SCREEN ? "screen" : "window",
                !picked ? source.id() : source.kind() == Source.Kind.WINDOW ? "window" : place == null ? "" : place)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        Sender.thread("video-overlay-size", () -> {
            try (BufferedReader in = process.inputReader()) {
                for (String line; (line = in.readLine()) != null;) {
                    String[] p = line.split(" ");
                    if (picture == null) {
                        listener.works(p.length > 2 && p[2].equals("recorded"));
                    }
                    picture = new Rectangle(0, 0, Integer.parseInt(p[0]), Integer.parseInt(p[1]));
                }
            } catch (IOException | NumberFormatException e) {
                // it ended
            }
            if (!closed) {
                log.info("You cannot see on your screen where viewers point, they can");
                listener.failed();
            }
        });
        Sender.thread("video-overlay", this::run);
    }

    void move(int who, String name, int colour, double x, double y, Pointers.Kind kind) {
        pointers.move(who, name, colour, x, y, kind, Sync.now());
        synchronized (this) {
            notifyAll();
        }
    }

    void gone(int who) {
        pointers.gone(who, Sync.now());
    }

    private void run() {
        byte[] last = null;
        try (OutputStream out = process.getOutputStream()) {
            while (!closed && process.isAlive()) {
                Rectangle all = picture;
                double now = Sync.now();
                if (all == null || !pointers.any(now)) {
                    last = null;
                    out.write(new byte[16]);
                    out.flush();
                    synchronized (this) {
                        wait(1000);
                    }
                    continue;
                }
                double size = Math.max(18, all.height / 45.0);
                Rectangle part = pointers.bounds(all, size, now).intersection(all);
                if (!part.isEmpty()) {
                    BufferedImage image = new BufferedImage(part.width, part.height, BufferedImage.TYPE_INT_ARGB_PRE);
                    Graphics2D g = image.createGraphics();
                    g.translate(-part.x, -part.y);
                    pointers.draw(g, all, size, now);
                    g.dispose();
                    int[] points = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
                    ByteBuffer b = ByteBuffer.allocate(16 + points.length * 4).order(ByteOrder.LITTLE_ENDIAN);
                    b.putInt(part.x).putInt(part.y).putInt(part.width).putInt(part.height).asIntBuffer().put(points);
                    if (!java.util.Arrays.equals(last, b.array())) { // nobody moves
                        last = b.array();
                        out.write(last);
                        out.flush();
                    }
                }
                double took = Sync.now() - now;
                Thread.sleep((long) Math.max(EVERY - took, took)); // half of the time at most, people far apart are a large picture
            }
        } catch (IOException e) {
            log.debug("Overlay: {}", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        closed = true;
        Tools.end(process);
        synchronized (this) {
            notifyAll();
        }
    }
}
