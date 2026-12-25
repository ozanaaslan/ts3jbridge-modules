package com.github.ozanaaslan.ts3jbridge.video;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;

/** Draws the symbols behind the names: a screen or camera with the number of viewers, and an eye. */
final class Signs {

    private static final int H = 48;
    private static final Color LIVE = new Color(0xE05252);
    private static final Color EYE = new Color(0x7D8894);

    private Signs() {}

    /** @param viewers how many watch, at most 999 are shown */
    static BufferedImage draw(String kind, int viewers, boolean watches) {
        Font font = new Font(Font.SANS_SERIF, Font.BOLD, 30);
        String count = kind != null && viewers > 0 ? String.valueOf(Math.min(999, viewers)) : "";
        int first = kind == null ? 0 : 60 + 19 * count.length() + (count.isEmpty() ? 0 : 6);
        int second = watches ? 60 : 0;
        int gap = kind != null && watches ? 6 : 0;
        BufferedImage p = new BufferedImage(Math.max(1, first + gap + second), H, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = p.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setStroke(new BasicStroke(4.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        if (kind != null) {
            g.setColor(LIVE);
            if (kind.equals("CAMERA")) {
                g.fill(new RoundRectangle2D.Double(12, 15, 24, 18, 6, 6));
                Path2D lens = new Path2D.Double();
                lens.moveTo(38, 24);
                lens.lineTo(48, 16);
                lens.lineTo(48, 32);
                lens.closePath();
                g.fill(lens);
            } else {
                g.draw(new RoundRectangle2D.Double(13, 11, 34, 21, 5, 5));
                g.drawLine(22, 38, 38, 38);
            }
            g.setFont(font);
            g.drawString(count, 56, 35);
        }
        if (watches) {
            g.translate(first + gap, 0);
            g.setColor(EYE);
            Path2D eye = new Path2D.Double();
            eye.moveTo(11, 24);
            eye.quadTo(30, 5, 49, 24);
            eye.quadTo(30, 43, 11, 24);
            eye.closePath();
            g.draw(eye);
            g.fill(new Ellipse2D.Double(24, 18, 12, 12));
        }
        g.dispose();
        return p;
    }
}
