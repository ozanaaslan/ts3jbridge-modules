package com.github.ozanaaslan.ts3jbridge.video;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.EventQueue;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.geom.Area;
import java.awt.geom.Point2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.JComponent;

/** The picture of one video, and where people point on it. */
final class Screen extends JComponent {

    private static final long serialVersionUID = 1L;
    private static final double ROUND = 14;

    private record Pictures(BufferedImage back, BufferedImage front) {
        Pictures(int width, int height) {
            this(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB));
        }
    }

    final transient Pointers pointers = new Pointers();
    private volatile transient Pictures pictures;
    private final AtomicBoolean asked = new AtomicBoolean();
    private volatile boolean any;
    private String label; // null: it is clear whose it is
    private boolean chosen;
    private boolean fill;
    private transient Rectangle pointed;
    private transient Rectangle fresh; // the part of the picture that has changed and is not drawn yet; guarded by the front picture
    private transient Area corners;
    private transient Dimension cornered;

    Screen(int width, int height) {
        setOpaque(true);
        pictures = new Pictures(width, height);
    }

    /** It goes on with another size. */
    void size(int width, int height) {
        BufferedImage now = pictures.front;
        if (now.getWidth() != width || now.getHeight() != height) {
            any = false;
            pictures = new Pictures(width, height);
            repaint();
        }
    }

    /** From the thread of the decoder. */
    void picture(byte[] points, int width) {
        Pictures p = pictures;
        int[] to = ((DataBufferInt) p.back.getRaster().getDataBuffer()).getData();
        if (points.length != to.length * 4 || width != p.back.getWidth()) {
            return; // the last ones of the size before
        }
        ByteBuffer.wrap(points).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(to);
        synchronized (p.front) {
            Rectangle part = take(to, ((DataBufferInt) p.front.getRaster().getDataBuffer()).getData(), width);
            if (!any) {
                part = new Rectangle(0, 0, width, to.length / width);
            }
            if (part == null) {
                return; // on a shared screen most pictures are like the one before
            }
            fresh = fresh == null ? part : fresh.union(part);
        }
        any = true;
        if (asked.compareAndSet(false, true)) { // never more than one waiting
            EventQueue.invokeLater(() -> {
                asked.set(false);
                Rectangle part;
                synchronized (p.front) {
                    part = fresh;
                    fresh = null;
                }
                if (part == null || p != pictures) {
                    repaint();
                } else {
                    repaint(shown(part));
                }
            });
        }
    }

    /**
     * Copies what is different. Drawing it, sending it to the desktop and putting the desktop together costs far more than
     * finding it, above all on Wayland, where the picture goes through two programs.
     *
     * @return the part of the picture, null if nothing is different
     */
    static Rectangle take(int[] from, int[] to, int width) {
        int left = width;
        int right = -1;
        int top = -1;
        int bottom = -1;
        for (int y = 0; y < from.length / width; y++) {
            int at = y * width;
            int first = java.util.Arrays.mismatch(from, at, at + width, to, at, at + width);
            if (first < 0) {
                continue;
            }
            top = top < 0 ? y : top;
            bottom = y;
            left = Math.min(left, first);
            int last = width - 1;
            while (last > right && last > first && from[at + last] == to[at + last]) {
                last--;
            }
            right = Math.max(right, last);
            System.arraycopy(from, at + first, to, at + first, width - first);
        }
        return bottom < 0 ? null : new Rectangle(left, top, right - left + 1, bottom - top + 1);
    }

    /** Where this part of the picture is in here. */
    private Rectangle shown(Rectangle part) {
        Rectangle all = place();
        BufferedImage front = pictures.front;
        double a = all.width / (double) front.getWidth();
        double b = all.height / (double) front.getHeight();
        int x = (int) Math.floor(all.x + part.x * a) - 2; // a point is mixed with those beside it
        int y = (int) Math.floor(all.y + part.y * b) - 2;
        return new Rectangle(x, y, (int) Math.ceil(all.x + (part.x + part.width) * a) + 2 - x, (int) Math.ceil(all.y + (part.y + part.height) * b) + 2 - y);
    }

    boolean hasPicture() {
        return any;
    }

    /** What is seen now, in full size; null if there is nothing yet. */
    BufferedImage copy() {
        BufferedImage from = pictures.front;
        if (!any) {
            return null;
        }
        BufferedImage copy = new BufferedImage(from.getWidth(), from.getHeight(), BufferedImage.TYPE_INT_RGB);
        synchronized (from) {
            copy.createGraphics().drawImage(from, 0, 0, null);
        }
        return copy;
    }

    void label(String text, boolean chosen) {
        if (!java.util.Objects.equals(text, label) || chosen != this.chosen) {
            label = text;
            this.chosen = chosen;
            repaint();
        }
    }

    /** Without black edges, but the picture is cut off. */
    void fill(boolean on) {
        fill = on;
        repaint();
    }

    boolean fills() {
        return fill;
    }

    /** Shows where people point now, without drawing everything again. @return whether there is anything */
    boolean point(double now) {
        boolean there = pointers.any(now);
        Rectangle place = place();
        Rectangle here = there ? pointers.bounds(place, size(place), now) : null;
        if (here != null) {
            here.grow(2, 2);
        }
        if (here != null || pointed != null) {
            repaint(here == null ? pointed : pointed == null ? here : here.union(pointed));
        }
        pointed = here;
        return there;
    }

    private static double size(Rectangle place) {
        return Math.max(14, Math.min(30, place.height / 40.0));
    }

    /** Where the picture is in here. */
    Rectangle place() {
        BufferedImage front = pictures.front;
        double a = getWidth() / (double) front.getWidth();
        double b = getHeight() / (double) front.getHeight();
        double scale = fill ? Math.max(a, b) : Math.min(a, b);
        int w = (int) Math.round(front.getWidth() * scale);
        int h = (int) Math.round(front.getHeight() * scale);
        return new Rectangle((getWidth() - w) / 2, (getHeight() - h) / 2, w, h);
    }

    /** From 0 to 1; null if it is beside the picture. */
    Point2D on(Point p) {
        Rectangle r = place();
        return r.isEmpty() || !r.contains(p) || !contains(p) ? null : new Point2D.Double((p.x - r.x) / (double) r.width, (p.y - r.y) / (double) r.height);
    }

    /** What is outside of the round corners. */
    private Area corners() {
        Dimension now = getSize();
        if (corners == null || !now.equals(cornered)) {
            corners = new Area(new Rectangle(now));
            corners.subtract(new Area(Look.round(0, 0, now.width, now.height, ROUND)));
            cornered = now;
        }
        return corners;
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setColor(Look.STAGE);
        g2.fillRect(0, 0, getWidth(), getHeight());
        if (any) {
            Rectangle r = place();
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            BufferedImage front = pictures.front;
            synchronized (front) {
                g2.drawImage(front, r.x, r.y, r.width, r.height, null);
            }
            double now = Sync.now();
            if (pointers.any(now)) {
                pointers.draw(g2, r, size(r), now);
            }
        } else {
            Graphics2D s = Look.smooth(g2);
            String text = "Waiting for the first picture...";
            s.setColor(Color.GRAY);
            s.drawString(text, Math.max(12, (getWidth() - s.getFontMetrics().stringWidth(text)) / 2), getHeight() / 2);
            s.dispose();
        }
        if (label != null) {
            Graphics2D s = Look.smooth(g2);
            s.setFont(Look.small(this));
            var m = s.getFontMetrics();
            String text = label;
            while (m.stringWidth(text) > getWidth() - 28 && text.length() > 1) {
                text = text.substring(0, text.length() - 1);
            }
            s.setColor(new Color(15, 17, 19, 185));
            s.fill(Look.round(8, 8, m.stringWidth(text) + 16, m.getHeight() + 6, 1.7 * Look.CORNER));
            s.setColor(Color.WHITE);
            s.drawString(text, 16, 11 + m.getAscent());
            s.setColor(Look.STAGE);
            s.fill(corners());
            if (chosen) {
                s.setColor(Look.highlight());
                s.setStroke(new BasicStroke(2));
                s.draw(Look.round(1, 1, getWidth() - 2, getHeight() - 2, ROUND));
            }
            s.dispose();
        }
        g2.dispose();
    }
}
