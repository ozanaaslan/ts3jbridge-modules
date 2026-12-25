package com.github.ozanaaslan.ts3jbridge.video;

import java.awt.AlphaComposite;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.geom.Path2D;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/**
 * The mice of the people who watch a video, as arrows with their names. Who holds the button down points, with a trail
 * like that of a laser pointer, and who clicks marks a place for a while. Nothing on the shared computer can be clicked
 * with it. Whoever does not move disappears after a while. Places go from 0 to 1.
 *
 * <p>The places of others arrive about thirty times a second and not evenly. In between their mouse glides: it follows
 * like something on a spring, a twentieth of a second behind.
 */
final class Pointers {

    /** What somebody does with the mouse. The order is part of what is sent; earlier versions only know the first. */
    enum Kind {
        POINTS,
        LOOKS,
        MARKS
    }

    static final int COLOURS = 8;
    private static final Color[] PALETTE = {new Color(0xE5484D), new Color(0x3B82F6), new Color(0x30A46C), new Color(0xF5A524), new Color(0x8E4EC6), new Color(0x12A5B8),
            new Color(0xE54598), new Color(0x7C8B2F)};
    private static final int MOST = 50;
    private static final double STAYS = 500; // milliseconds that the trail stays
    private static final double FADES = 900;
    private static final double STILL = 4000; // the arrow without a movement
    private static final double GOES = 400;
    private static final double MARKED = 3000; // a click
    private static final double WAVE = 700; // one ring of it
    private static final double RING = 1.7; // its size, in arrows
    private static final int MARKS = 5; // of one person
    private static final double STEP = 8; // of gliding
    private static final double PULL = 1 - Math.exp(-STEP / 22);
    private static final double THERE = 1e-5;
    private static final int LEVELS = 12; // of fading

    /** @param first where the button went down, so no line leads there */
    private record Spot(double at, double x, double y, boolean first) {}

    private record Mark(double at, double x, double y) {}

    private static final class One {
        String name; // null: no arrow
        Color colour;
        double x; // where it is seen
        double y;
        double midX; // half way of the spring
        double midY;
        double toX; // where it really is
        double toY;
        double glided; // until this time
        boolean points;
        final ArrayDeque<Spot> trail = new ArrayDeque<>();
        final ArrayDeque<Mark> marks = new ArrayDeque<>();
        double until; // when the arrow begins to fade

        double arrow(double now) {
            return name == null ? 0 : seen(now);
        }

        double seen(double now) {
            return points ? 1 : Math.max(0, Math.min(1, 1 - (now - until) / GOES));
        }

        void jump(double x, double y, double now) {
            this.x = midX = toX = x;
            this.y = midY = toY = y;
            glided = now;
        }

        /** @param end all the way, however long that would take */
        void glide(double now, boolean end) {
            while (Math.abs(toX - x) + Math.abs(toY - y) > THERE && (end || glided + STEP <= now)) {
                glided += end ? 0 : STEP;
                midX += (toX - midX) * PULL;
                midY += (toY - midY) * PULL;
                x += (midX - x) * PULL;
                y += (midY - y) * PULL;
                if (points) {
                    trail.add(new Spot(glided, x, y, false));
                }
            }
            if (Math.abs(toX - x) + Math.abs(toY - y) <= THERE) {
                glided = now;
            }
        }
    }

    private final Map<Integer, One> people = new HashMap<>();

    static double trail(double age) {
        return Math.max(0, Math.min(1, 1 - (age - STAYS) / FADES));
    }

    /** @param name null for the user, who sees the own mouse anyway */
    synchronized void move(int who, String name, int colour, double x, double y, Kind kind, double now) {
        One o = people.get(who);
        if (o == null) {
            if (people.size() >= MOST) {
                return;
            }
            people.put(who, o = new One());
        }
        o.name = name;
        o.colour = PALETTE[Math.floorMod(colour, COLOURS)];
        if (kind == Kind.MARKS) {
            o.marks.add(new Mark(now, x, y));
            if (o.marks.size() > MARKS) {
                o.marks.remove();
            }
            return;
        }
        boolean moved = o.toX != x || o.toY != y || o.until == 0;
        boolean began = kind == Kind.POINTS && !o.points;
        boolean other = name != null; // the user must not see a trail that is behind the own mouse
        o.glide(now, o.points && kind != Kind.POINTS); // the line ends where the button was let go
        if (other && !began && o.arrow(now) > 0) {
            o.toX = x;
            o.toY = y;
        } else {
            o.jump(x, y, now);
        }
        if (kind == Kind.POINTS && (began || moved && !other)) {
            Spot last = o.trail.peekLast();
            if (!began && last != null && now - last.at > STAYS) { // stood still: the line begins there, but now
                o.trail.add(new Spot(now, last.x, last.y, true));
            }
            o.trail.add(new Spot(now, x, y, began));
        }
        if (moved || o.points != (kind == Kind.POINTS)) {
            o.until = now + STILL;
        }
        o.points = kind == Kind.POINTS;
    }

    synchronized void gone(int who, double now) {
        One o = people.get(who);
        if (o != null) {
            o.glide(now, o.points);
            o.points = false;
            o.until = Math.min(o.until, now);
        }
    }

    synchronized void clear() {
        people.clear();
    }

    /** Moves everything to where it is now. @return whether there is something to see */
    synchronized boolean any(double now) {
        people.values().removeIf(o -> {
            o.glide(now, false);
            while (!o.trail.isEmpty() && trail(now - o.trail.peek().at) == 0) {
                o.trail.remove();
            }
            while (!o.marks.isEmpty() && now - o.marks.peek().at > MARKED) {
                o.marks.remove();
            }
            return !o.points && o.arrow(now) == 0 && o.trail.isEmpty() && o.marks.isEmpty();
        });
        return !people.isEmpty();
    }

    /** What is drawn on, at most; null if nothing. @param size of the arrow */
    synchronized Rectangle bounds(Rectangle picture, double size, double now) {
        Rectangle all = null;
        for (One o : people.values()) {
            for (Spot s : o.trail) {
                all = with(all, picture, s.x, s.y, size, size, size);
            }
            for (Mark m : o.marks) {
                all = with(all, picture, m.x, m.y, size * (RING + 0.3), size * (RING + 0.3), size * (RING + 0.3));
            }
            if (o.points || o.arrow(now) > 0) {
                all = with(all, picture, o.x, o.y, size, size * 13, size * 3);
            }
        }
        return all;
    }

    private static Rectangle with(Rectangle all, Rectangle picture, double px, double py, double before, double right, double below) {
        double x = picture.x + px * picture.width;
        double y = picture.y + py * picture.height;
        Rectangle r = new Rectangle((int) (x - before), (int) (y - before), (int) (before + right) + 2, (int) (before + below) + 2);
        return all == null ? r : all.union(r);
    }

    /** @param size of the arrow in points */
    synchronized void draw(Graphics2D to, Rectangle picture, double size, double now) {
        Graphics2D g = (Graphics2D) to.create();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        for (One o : people.values()) {
            for (Mark m : o.marks) {
                mark(g, o.colour, picture.x + m.x * picture.width, picture.y + m.y * picture.height, size, now - m.at);
            }
            trail(g, o, picture, size, now);
            double x = picture.x + o.x * picture.width;
            double y = picture.y + o.y * picture.height;
            if (o.points) {
                g.setColor(faded(o.colour, 0.3));
                g.fill(circle(x, y, size * 0.6));
                g.setColor(o.colour);
                g.fill(circle(x, y, size * 0.24));
            }
            double seen = o.arrow(now);
            if (seen > 0) {
                arrow(g, o, x, y, size, seen);
            }
        }
        g.dispose();
    }

    /** A curve without corners. What fades equally is drawn in one go, otherwise one would see where the parts meet. */
    private static void trail(Graphics2D g, One o, Rectangle picture, double size, double now) {
        Spot[] all = o.trail.toArray(Spot[]::new);
        Path2D part = new Path2D.Double();
        int level = 0;
        for (int i = 0; i < all.length; i++) {
            Spot s = all[i];
            int here = (int) Math.ceil(trail(now - s.at) * LEVELS);
            boolean before = i > 0 && !s.first;
            boolean after = i < all.length - 1 && !all[i + 1].first;
            if (here != level) {
                trail(g, o.colour, part, size, level);
                part.reset();
                level = here;
            }
            double x = picture.x + s.x * picture.width;
            double y = picture.y + s.y * picture.height;
            if (!before || part.getCurrentPoint() == null) {
                part.moveTo(before ? picture.x + (s.x + all[i - 1].x) / 2 * picture.width : x, before ? picture.y + (s.y + all[i - 1].y) / 2 * picture.height : y);
            }
            if (before || after) {
                part.quadTo(x, y, after ? picture.x + (s.x + all[i + 1].x) / 2 * picture.width : x, after ? picture.y + (s.y + all[i + 1].y) / 2 * picture.height : y);
            }
        }
        trail(g, o.colour, part, size, level);
    }

    private static void trail(Graphics2D g, Color colour, Path2D part, double size, int level) {
        if (level > 0) {
            double seen = level / (double) LEVELS;
            g.setStroke(new BasicStroke((float) (size * 0.42), BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND));
            g.setColor(faded(colour, 0.3 * seen));
            g.draw(part);
            g.setStroke(new BasicStroke((float) (size * 0.2), BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND));
            g.setColor(faded(colour, 0.95 * seen));
            g.draw(part);
        }
    }

    /** A dot that stays, and rings that get larger. */
    private static void mark(Graphics2D g, Color colour, double x, double y, double size, double age) {
        double left = Math.max(0, Math.min(1, (MARKED - age) / GOES));
        g.setColor(faded(Color.WHITE, 0.9 * left));
        g.fill(circle(x, y, size * 0.32));
        g.setColor(faded(colour, left));
        g.fill(circle(x, y, size * 0.24));
        double wave = age % WAVE / WAVE;
        g.setStroke(new BasicStroke((float) Math.max(1.5, size * 0.14)));
        g.setColor(faded(colour, left * (1 - wave)));
        g.draw(circle(x, y, size * (0.3 + (RING - 0.3) * wave)));
    }

    private static java.awt.Shape circle(double x, double y, double r) {
        return new java.awt.geom.Ellipse2D.Double(x - r, y - r, 2 * r, 2 * r);
    }

    private static void arrow(Graphics2D g, One o, double x, double y, double size, double seen) {
        g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, (float) seen));
        Path2D shape = new Path2D.Double();
        double[] points = {0, 0, 0, 1, 0.26, 0.77, 0.7, 0.7};
        shape.moveTo(points[0], points[1]);
        for (int i = 2; i < points.length; i += 2) {
            shape.lineTo(points[i], points[i + 1]);
        }
        shape.closePath();
        AffineTransform at = AffineTransform.getTranslateInstance(x, y);
        at.scale(size, size);
        java.awt.Shape big = at.createTransformedShape(shape);
        g.setColor(o.colour);
        g.fill(big);
        g.setStroke(new BasicStroke((float) Math.max(1, size * 0.08), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.setColor(Color.WHITE);
        g.draw(big);
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, (int) Math.max(9, size * 0.62)));
        var m = g.getFontMetrics();
        String name = o.name;
        while (m.stringWidth(name) > size * 11 && name.length() > 1) {
            name = name.substring(0, name.length() - 1);
        }
        double pad = size * 0.3;
        double left = x + size * 0.75;
        double top = y + size * 0.85;
        g.setColor(o.colour);
        g.fill(Look.round(left, top, m.stringWidth(name) + 2 * pad, m.getHeight() + pad / 2, Look.CORNER));
        g.setColor(Color.WHITE);
        g.drawString(name, (float) (left + pad), (float) (top + pad / 4 + m.getAscent()));
        g.setComposite(AlphaComposite.SrcOver);
    }

    private static Color faded(Color c, double alpha) {
        return new Color(c.getRed(), c.getGreen(), c.getBlue(), (int) Math.round(255 * alpha));
    }
}
