package com.github.ozanaaslan.ts3jbridge.soundboard;

import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Line2D;
import java.util.function.UnaryOperator;
import javax.swing.BorderFactory;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.Timer;
import javax.swing.plaf.basic.BasicTextFieldUI;

/**
 * Changes one sound, inside the window. Not a dialog: Java cannot block windows that sit inside
 * TeamSpeak's, and reports errors when it tries.
 */
final class Editor extends JPanel {

    private static final long serialVersionUID = 1L;

    final transient BoardSound sound;
    private final JTextField name;
    private final Look.Slim volume;
    private final Range range;
    private int color;

    Editor(BoardSound sound, BoardPanel.Control control, Runnable close) {
        super(new BorderLayout(0, 8));
        this.sound = sound;
        color = sound.color();
        setOpaque(false);
        setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));

        name = new JTextField(sound.name(), 16) {
            private static final long serialVersionUID = 1L;

            @Override
            public void updateUI() {
                setUI(new BasicTextFieldUI());
                setBorder(new Look.FieldBorder());
                setOpaque(false);
            }

            @Override
            public Color getForeground() {
                return Look.text();
            }

            @Override
            public Color getCaretColor() {
                return Look.text();
            }
        };
        name.addFocusListener(new FocusAdapter() {
            @Override
            public void focusGained(FocusEvent e) {
                name.repaint();
            }

            @Override
            public void focusLost(FocusEvent e) {
                name.repaint();
            }
        });
        name.addActionListener(e -> save(control, close));
        JPanel top = new JPanel(new BorderLayout(12, 0));
        top.setOpaque(false);
        top.add(name, BorderLayout.CENTER);
        top.add(new Dots(), BorderLayout.EAST);
        add(top, BorderLayout.NORTH);

        range = new Range(control.wave(sound.id()));
        add(range, BorderLayout.CENTER);

        volume = new Look.Slim(0, BoardSound.MAX_VOLUME, sound.volume());
        JLabel percent = new JLabel(sound.volume() + " %");
        percent.setPreferredSize(new Dimension(percent.getFontMetrics(percent.getFont()).stringWidth("300 % "), percent.getPreferredSize().height));
        volume.addChangeListener(e -> percent.setText(volume.getValue() + " %"));
        JPanel loud = new JPanel(new BorderLayout(8, 0));
        loud.setOpaque(false);
        loud.add(new JLabel("Volume"), BorderLayout.WEST);
        loud.add(volume, BorderLayout.CENTER);
        loud.add(percent, BorderLayout.EAST);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.TRAILING, 6, 0));
        buttons.setOpaque(false);
        buttons.add(removeButton(control, close));
        Look.Flat listen = new Look.Flat("Try it", false, () -> control.tryOut(change(sound)));
        listen.setToolTipText("Only you hear it");
        buttons.add(listen);
        buttons.add(new Look.Flat("Cancel", false, close));
        buttons.add(new Look.Flat("Save", true, () -> save(control, close)));
        JPanel bottom = new JPanel(new BorderLayout(12, 0));
        bottom.setOpaque(false);
        bottom.add(loud, BorderLayout.CENTER);
        bottom.add(buttons, BorderLayout.EAST);
        add(bottom, BorderLayout.SOUTH);
    }

    /** The first click asks, the second one removes. */
    private Look.Flat removeButton(BoardPanel.Control control, Runnable close) {
        boolean[] sure = new boolean[1];
        Look.Flat[] button = new Look.Flat[1];
        Timer calm = new Timer(4000, e -> {
            sure[0] = false;
            button[0].setText("Remove");
        });
        calm.setRepeats(false);
        button[0] = new Look.Flat("Remove", false, () -> {
            if (sure[0]) {
                calm.stop();
                control.remove(sound);
                close.run();
            } else {
                sure[0] = true;
                button[0].setText("Really?");
                calm.restart();
            }
        });
        button[0].setToolTipText("Your original file stays");
        return button[0];
    }

    /** Puts what the user chose onto the sound as it is by now. */
    private BoardSound change(BoardSound s) {
        return new BoardSound(s.id(), s.file(), name.getText().isBlank() ? s.name() : name.getText().strip(),
                volume.getValue(), range.from, range.to, color);
    }

    private void save(BoardPanel.Control control, Runnable close) {
        UnaryOperator<BoardSound> change = this::change;
        control.change(sound.id(), change);
        close.run();
    }

    void focusName() {
        name.requestFocusInWindow();
        name.selectAll();
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = Look.smooth(g);
        g2.setColor(Look.card());
        g2.fill(Look.round(0, 0, getWidth(), getHeight(), Look.CORNER));
        Look.ring(g2, this, Look.line(), 1, Look.CORNER);
        g2.dispose();
    }

    private Color accent() {
        return Look.accent(color);
    }

    /** One small square for each colour; the first one means none. */
    private final class Dots extends JComponent {
        private static final long serialVersionUID = 1L;
        private static final int SIZE = 18;
        private static final int GAP = 5;

        Dots() {
            setPreferredSize(new Dimension((Look.COLORS + 1) * (SIZE + GAP) - GAP, SIZE));
            setToolTipText("A colour to find the sound more easily; the first one is none");
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent e) {
                    color = Math.max(0, Math.min(Look.COLORS, e.getX() / (SIZE + GAP)));
                    Editor.this.repaint();
                }
            });
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = Look.smooth(g);
            double top = (getHeight() - SIZE) / 2.0;
            for (int i = 0; i <= Look.COLORS; i++) {
                double x = i * (SIZE + GAP);
                if (i == 0) {
                    g2.setColor(Look.quiet());
                    g2.setStroke(new BasicStroke(1f));
                    g2.draw(Look.round(x + 3.5, top + 3.5, SIZE - 7, SIZE - 7, 3));
                    g2.draw(new Line2D.Double(x + 5, top + SIZE - 5, x + SIZE - 5, top + 5));
                } else {
                    g2.setColor(Look.accent(i));
                    g2.fill(Look.round(x + 3, top + 3, SIZE - 6, SIZE - 6, 3));
                }
                if (i == color) {
                    g2.setColor(Look.text());
                    g2.setStroke(new BasicStroke(1.2f));
                    g2.draw(Look.round(x + 0.75, top + 0.75, SIZE - 1.5, SIZE - 1.5, 5));
                }
            }
            g2.dispose();
        }
    }

    /** The whole sound with two handles: only the part between them is played. */
    final class Range extends JComponent {
        private static final long serialVersionUID = 1L;
        private static final int EDGE = 6;
        private static final double SHORTEST = 0.05;

        private final transient Wave wave;
        private double from;
        private double to;
        private boolean movingEnd;

        Range(Wave wave) {
            this.wave = wave;
            from = sound.from();
            to = sound.to();
            setPreferredSize(new Dimension(200, 74));
            if (wave == null) {
                return;
            }
            setToolTipText("Drag the handles to cut the sound");
            setCursor(Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR));
            MouseAdapter mouse = new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent e) {
                    movingEnd = Math.abs(e.getX() - x(end())) < Math.abs(e.getX() - x(from)) || e.getX() > x(end());
                    drag(e.getX());
                }

                @Override
                public void mouseDragged(MouseEvent e) {
                    drag(e.getX());
                }
            };
            addMouseListener(mouse);
            addMouseMotionListener(mouse);
        }

        private double end() {
            return to > 0 ? Math.min(to, wave.seconds()) : wave.seconds();
        }

        private double x(double time) {
            return EDGE + time / wave.seconds() * (getWidth() - 2 * EDGE);
        }

        private void drag(int x) {
            double time = Math.max(0, Math.min(1, (x - EDGE) / (double) (getWidth() - 2 * EDGE))) * wave.seconds();
            if (movingEnd) {
                double end = Math.max(time, from + SHORTEST);
                to = end >= wave.seconds() - 0.01 ? 0 : end;
            } else {
                from = Math.max(0, Math.min(time, end() - SHORTEST));
            }
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = Look.smooth(g);
            g2.setFont(Look.small(this));
            int text = g2.getFontMetrics().getHeight();
            int h = getHeight() - text - 2;
            Color accent = accent();
            g2.setColor(Look.mix(Look.card(), Look.text(), Look.plain() ? 0 : 0.04));
            g2.fill(Look.round(0, 0, getWidth(), h, Look.CORNER));
            g2.setColor(Look.quiet());
            if (wave == null) {
                g2.drawString("The sound is still being read. Open this again in a moment to cut it.", 10, h / 2 + 4);
                g2.dispose();
                return;
            }
            int count = Math.max(10, (getWidth() - 2 * EDGE) / 4);
            Look.bars(g2, wave.bars(0, 0, count), EDGE, 6, getWidth() - 2 * EDGE, h - 12, -1, accent, Look.mix(Look.card(), Look.text(), 0.55));
            // outside of the chosen part
            Color c = Look.card();
            g2.setColor(new Color(c.getRed(), c.getGreen(), c.getBlue(), 200));
            double a = x(from);
            double b = x(end());
            g2.fill(new java.awt.geom.Rectangle2D.Double(0, 0, a, h));
            g2.fill(new java.awt.geom.Rectangle2D.Double(b, 0, getWidth() - b, h));
            g2.setColor(accent);
            g2.setStroke(new BasicStroke(1.5f));
            g2.draw(Look.round(a, 0.75, b - a, h - 1.5, 2));
            g2.fill(Look.round(a - 2.5, h / 2.0 - 9, 5, 18, 2));
            g2.fill(Look.round(b - 2.5, h / 2.0 - 9, 5, 18, 2));
            g2.setColor(Look.quiet());
            int base = getHeight() - g2.getFontMetrics().getDescent();
            // the times below their handles; no room for the length between them on a short part
            String first = Look.time(from);
            String last = Look.time(end());
            int firstWidth = g2.getFontMetrics().stringWidth(first);
            int lastWidth = g2.getFontMetrics().stringWidth(last);
            double firstX = Math.max(EDGE, Math.min(a - firstWidth / 2.0, getWidth() - EDGE - lastWidth - firstWidth - 8.0));
            double lastX = Math.max(firstX + firstWidth + 8, Math.min(b - lastWidth / 2.0, getWidth() - EDGE - lastWidth));
            g2.drawString(first, (float) firstX, base);
            g2.drawString(last, (float) lastX, base);
            String length = Look.time(end() - from) + " long";
            int lengthWidth = g2.getFontMetrics().stringWidth(length);
            double middle = (firstX + firstWidth + lastX) / 2;
            if (lastX - firstX - firstWidth > lengthWidth + 24) {
                g2.drawString(length, (float) (middle - lengthWidth / 2.0), base);
            }
            g2.dispose();
        }
    }
}
