package com.github.ozanaaslan.ts3jbridge.soundboard;

import java.awt.Color;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.geom.Rectangle2D;

/** The usual look, and the colours and bars of the board. */
final class Look extends com.github.ozanaaslan.ts3jbridge.api.ui.Look {

    private Look() {}

    private static final Color[] ACCENTS = {
        new Color(0x4F7CAC), new Color(0x7A6BA8), new Color(0xA8648A), new Color(0xB4544F),
        new Color(0xBF7A45), new Color(0xB39B4A), new Color(0x5E9468), new Color(0x4B9490)
    };

    static final int COLORS = ACCENTS.length;

    /** The colour the user chose, or the usual highlight colour for 0. */
    static Color accent(int color) {
        return color == 0 ? highlight() : ACCENTS[color - 1];
    }

    /** Bars around the middle of the given area; the part up to {@code done} (0 to 1) gets the first colour. */
    static void bars(Graphics2D g, float[] bars, double x, double y, double w, double h, double done, Color before, Color after) {
        double step = w / bars.length;
        double width = Math.max(1, step * 0.5);
        for (int i = 0; i < bars.length; i++) {
            double height = Math.max(width, bars[i] * h);
            g.setColor((i + 0.5) / bars.length <= done ? before : after);
            g.fill(new Rectangle2D.Double(x + i * step, y + (h - height) / 2, width, height));
        }
    }

    static String shorten(String s, FontMetrics m, int width) {
        if (m.stringWidth(s) <= width) {
            return s;
        }
        int end = s.length();
        while (end > 0 && m.stringWidth(s.substring(0, end) + "\u2026") > width) {
            end--;
        }
        return s.substring(0, end).stripTrailing() + "\u2026";
    }

    static String time(double seconds) {
        return seconds < 60 ? String.format(java.util.Locale.ROOT, "%.1f s", seconds) : (int) seconds / 60 + ":" + String.format("%02d", (int) seconds % 60);
    }
}
