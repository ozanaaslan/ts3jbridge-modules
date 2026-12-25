package com.github.ozanaaslan.ts3jbridge.video;

import java.awt.BasicStroke;
import java.awt.Graphics2D;
import java.awt.geom.Arc2D;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;

/** What is on the buttons over a video, drawn with lines on a field of 17 by 17. */
enum Symbol {
    SOUND {
        @Override
        void draw(Graphics2D g) {
            speaker(g);
            g.draw(new Arc2D.Double(7.5, 5.2, 6.6, 6.6, -45, 90, Arc2D.OPEN));
            g.draw(new Arc2D.Double(4.5, 2.5, 12, 12, -45, 90, Arc2D.OPEN));
        }
    },
    MUTED {
        @Override
        void draw(Graphics2D g) {
            speaker(g);
            lines(g, 11, 6.5, 15, 10.5);
            lines(g, 15, 6.5, 11, 10.5);
        }
    },
    ALL {
        @Override
        void draw(Graphics2D g) {
            for (int i = 0; i < 4; i++) {
                g.draw(new RoundRectangle2D.Double(2.5 + i % 2 * 6.7, 3 + i / 2 * 6, 5.2, 4.6, 1.5, 1.5));
            }
        }
    },
    LARGE {
        @Override
        void draw(Graphics2D g) {
            g.draw(new RoundRectangle2D.Double(2.2, 2.8, 12.6, 7.2, 1.5, 1.5));
            g.draw(new RoundRectangle2D.Double(2.2, 12, 5.4, 2.4, 1, 1));
            g.draw(new RoundRectangle2D.Double(9.4, 12, 5.4, 2.4, 1, 1));
        }
    },
    OUT {
        @Override
        void draw(Graphics2D g) {
            lines(g, 9.5, 3, 14, 3, 14, 7.5);
            lines(g, 14, 3, 8.5, 8.5);
            lines(g, 7, 4, 3, 4, 3, 14, 13, 14, 13, 10);
        }
    },
    BACK {
        @Override
        void draw(Graphics2D g) {
            lines(g, 13, 8.5, 8.5, 8.5, 8.5, 4);
            lines(g, 8.5, 8.5, 14, 3);
            lines(g, 5.5, 4, 3, 4, 3, 14, 13, 14, 13, 11.5);
        }
    },
    FULL {
        @Override
        void draw(Graphics2D g) {
            lines(g, 3, 6.5, 3, 3, 6.5, 3);
            lines(g, 10.5, 3, 14, 3, 14, 6.5);
            lines(g, 14, 10.5, 14, 14, 10.5, 14);
            lines(g, 6.5, 14, 3, 14, 3, 10.5);
        }
    },
    SMALL {
        @Override
        void draw(Graphics2D g) {
            lines(g, 6.5, 3, 6.5, 6.5, 3, 6.5);
            lines(g, 14, 6.5, 10.5, 6.5, 10.5, 3);
            lines(g, 10.5, 14, 10.5, 10.5, 14, 10.5);
            lines(g, 3, 10.5, 6.5, 10.5, 6.5, 14);
        }
    },
    MORE {
        @Override
        void draw(Graphics2D g) {
            for (double x : new double[] {3.8, 8.5, 13.2}) {
                g.fill(new Ellipse2D.Double(x - 1.3, 7.2, 2.6, 2.6));
            }
        }
    };

    abstract void draw(Graphics2D g);

    /** @param size of the whole field */
    void draw(Graphics2D on, double x, double y, double size) {
        Graphics2D g = (Graphics2D) on.create();
        g.translate(x, y);
        g.scale(size / 17, size / 17);
        g.setStroke(new BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        draw(g);
        g.dispose();
    }

    private static void speaker(Graphics2D g) {
        Path2D p = path(2.5, 6.5, 5.1, 6.5, 8.5, 3.6, 8.5, 13.4, 5.1, 10.5, 2.5, 10.5);
        p.closePath();
        g.draw(p);
    }

    private static void lines(Graphics2D g, double... at) {
        g.draw(path(at));
    }

    private static Path2D path(double... at) {
        Path2D p = new Path2D.Double();
        p.moveTo(at[0], at[1]);
        for (int i = 2; i < at.length; i += 2) {
            p.lineTo(at[i], at[i + 1]);
        }
        return p;
    }
}
