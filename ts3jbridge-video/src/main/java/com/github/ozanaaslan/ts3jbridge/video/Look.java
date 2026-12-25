package com.github.ozanaaslan.ts3jbridge.video;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Graphics;
import java.awt.geom.Ellipse2D;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComponent;

/** The usual look, and what lies over videos. */
final class Look extends com.github.ozanaaslan.ts3jbridge.api.ui.Look {

    private Look() {}

    /** For a window with videos. */
    static java.awt.Image icon() {
        java.awt.image.BufferedImage i = new java.awt.image.BufferedImage(64, 64, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = smooth(i.getGraphics());
        g.setColor(new Color(0x3B82F6));
        g.fill(round(2, 8, 60, 48, 18));
        g.setColor(Color.WHITE);
        g.fillPolygon(new int[] {25, 25, 46}, new int[] {19, 45, 32}, 3);
        g.dispose();
        return i;
    }

    /** A person: the first letter of the name on a colour of its own. */
    static final class Face extends JComponent {
        private static final long serialVersionUID = 1L;
        private static final int[] COLORS = {0x4f7cac, 0xb0567f, 0x5d8a4e, 0xb3743a, 0x7a63b0, 0x3d8f8a};
        private final String name;

        Face(String name) {
            this.name = name;
            setPreferredSize(new Dimension(30, 30));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = smooth(g);
            Color color = new Color(COLORS[Math.floorMod(name.hashCode(), COLORS.length)]);
            double y = (getHeight() - 30) / 2.0;
            g2.setColor(mix(card(), color, dark() ? 0.35 : 0.2));
            g2.fill(new Ellipse2D.Double(0, y, 30, 30));
            g2.setColor(dark() ? mix(color, Color.WHITE, 0.45) : mix(color, Color.BLACK, 0.15));
            g2.setFont(bold(this).deriveFont(13f));
            String first = name.isEmpty() ? "?" : name.substring(0, name.offsetByCodePoints(0, 1)).toUpperCase(java.util.Locale.ROOT);
            var m = g2.getFontMetrics();
            g2.drawString(first, (30 - m.stringWidth(first)) / 2f, (float) (y + (30 - m.getHeight()) / 2.0 + m.getAscent()));
            g2.dispose();
        }
    }

    /** Behind the videos, and what is over them: the same in every skin, like the controls of other players. */
    static final Color STAGE = new Color(0x0F1113);

    static final Color LEAVE = new Color(0xC23B3B);

    /** A button over a video: a white symbol, or white text on red. */
    static final class Over extends JButton {
        private static final long serialVersionUID = 1L;
        private final transient Symbol symbol;

        /** @param symbol null for the text itself */
        Over(Symbol symbol, String text, String help, Runnable action) {
            this.symbol = symbol;
            setOpaque(false);
            setContentAreaFilled(false);
            setFocusPainted(false);
            setBorder(BorderFactory.createEmptyBorder());
            setRolloverEnabled(true);
            setToolTipText(help);
            setRequestFocusEnabled(false); // a click leaves no frame behind; the keyboard still gets here
            getAccessibleContext().setAccessibleName(text);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addActionListener(e -> action.run());
        }

        private String text() {
            return getAccessibleContext().getAccessibleName();
        }

        @Override
        public Dimension getPreferredSize() {
            return new Dimension(symbol != null ? 32 : getFontMetrics(bold(this)).stringWidth(text()) + 24, 30);
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = smooth(g);
            boolean over = getModel().isRollover();
            boolean down = getModel().isPressed();
            if (symbol == null) {
                g2.setColor(down ? mix(LEAVE, Color.BLACK, 0.2) : over ? mix(LEAVE, Color.WHITE, 0.15) : LEAVE);
                g2.fill(round(0, 0, getWidth(), getHeight(), 2 * CORNER));
            } else if (over || down) {
                g2.setColor(new Color(255, 255, 255, down ? 80 : 45));
                g2.fill(round(0, 0, getWidth(), getHeight(), 2 * CORNER));
            }
            g2.setColor(Color.WHITE);
            if (isFocusOwner()) {
                g2.setStroke(new BasicStroke(1.5f));
                g2.draw(round(1, 1, getWidth() - 2, getHeight() - 2, 2 * CORNER));
            }
            if (symbol == null) {
                g2.setFont(bold(this));
                var m = g2.getFontMetrics();
                g2.drawString(text(), (getWidth() - m.stringWidth(text())) / 2, (getHeight() - m.getHeight()) / 2 + m.getAscent());
            } else {
                symbol.draw(g2, (getWidth() - 17) / 2.0, (getHeight() - 17) / 2.0, 17);
            }
            g2.dispose();
        }
    }
}
