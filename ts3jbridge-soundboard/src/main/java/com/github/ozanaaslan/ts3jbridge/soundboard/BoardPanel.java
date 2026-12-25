package com.github.ozanaaslan.ts3jbridge.soundboard;

import com.github.ozanaaslan.ts3jbridge.api.settings.Setting;
import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridLayout;
import java.awt.LayoutManager;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.datatransfer.DataFlavor;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollBar;
import javax.swing.JScrollPane;
import javax.swing.Scrollable;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.TransferHandler;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.plaf.basic.BasicButtonUI;

/** The window: one card for each sound. Swing thread only. */
final class BoardPanel extends JPanel {

    private static final long serialVersionUID = 1L;

    /** What the buttons do. Nothing here waits. */
    interface Control {
        List<BoardSound> sounds();

        /** What the sound looks like, or null while that is not known yet. */
        Wave wave(String id);

        /** Plays it, or the one of the server if those are shown. */
        void press(String id);

        void play(String id);

        /** The Shadow server the user is on, if it has a soundboard, or empty. */
        String server();

        /** Whether its sounds are shown instead of those of the user. */
        boolean isShared();

        void share(boolean value);

        boolean mayEdit();

        /** Whether the user may give sounds to the server. */
        boolean mayPublish();

        void publish(BoardSound sound);

        /** For one of the server. */
        void rename(BoardSound sound, String name);

        /** Plays it for the user alone, as it is given. */
        void tryOut(BoardSound sound);

        void stop();

        /** 0 to 1, or below 0 if this sound is not playing. */
        double progress(String id);

        void add(List<Path> files);

        void change(String id, UnaryOperator<BoardSound> change);

        void move(String id, int by);

        void remove(BoardSound sound);

        Setting<Integer> volumeForOthers();

        Setting<Integer> volumeForMe();

        String status();
    }

    private final transient Control control;
    private final Grid grid = new Grid();
    private final JLabel status = new JLabel(" ") {
        private static final long serialVersionUID = 1L;

        @Override
        public Color getForeground() {
            return Look.quiet();
        }
    };
    private final JPanel south = new JPanel(new BorderLayout(0, 10));
    private final Timer timer = new Timer(33, e -> animate());
    private transient Editor editor;
    private final JPanel tabs = new JPanel(new FlowLayout(FlowLayout.LEADING, 0, 0));
    private final Look.Flat add;
    private final JPanel volumes; // of the own sounds
    private int looks;
    private String shownTabs = "";

    BoardPanel(Control control) {
        super(new BorderLayout(0, 10));
        this.control = control;
        setBorder(BorderFactory.createEmptyBorder(12, 12, 8, 12));

        JScrollPane scroll = new JScrollPane(grid, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.setOpaque(false);
        scroll.getViewport().setOpaque(false);
        scroll.setViewportBorder(null);
        scroll.setVerticalScrollBar(new JScrollBar() {
            private static final long serialVersionUID = 1L;

            @Override
            public void updateUI() {
                Look.slimScrollBar(this); // also after TeamSpeak's skin has changed
            }
        });
        scroll.getVerticalScrollBar().setUnitIncrement(20);
        add(scroll, BorderLayout.CENTER);
        tabs.setOpaque(false);
        add(tabs, BorderLayout.NORTH);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEADING, 0, 0));
        buttons.setOpaque(false);
        add = new Look.Flat("Add sounds", true, this::choose);
        buttons.add(add);
        buttons.add(javax.swing.Box.createHorizontalStrut(6));
        buttons.add(new Look.Flat("Stop", false, control::stop));
        volumes = new JPanel(new GridLayout(1, 2, 16, 0));
        volumes.setOpaque(false);
        volumes.add(volume("Others", control.volumeForOthers()));
        volumes.add(volume("Me", control.volumeForMe()));
        JPanel bar = new JPanel(new BorderLayout(18, 6));
        bar.setOpaque(false);
        bar.add(buttons, BorderLayout.WEST);
        bar.add(volumes, BorderLayout.CENTER);
        status.putClientProperty("html.disable", Boolean.TRUE);
        bar.add(status, BorderLayout.SOUTH);
        south.setOpaque(false);
        south.add(bar, BorderLayout.SOUTH);
        add(south, BorderLayout.SOUTH);

        setTransferHandler(new FileDrop());
        refresh();
    }

    @Override
    public void addNotify() {
        super.addNotify();
        timer.start();
    }

    @Override
    public void removeNotify() {
        timer.stop();
        super.removeNotify();
    }

    /** Shows the sounds as they are now. Cards that are still right stay, so that nothing flickers. */
    void refresh() {
        Map<String, Card> old = new HashMap<>();
        for (Component c : grid.getComponents()) {
            if (c instanceof Card card) {
                old.put(card.sound.id(), card);
            }
        }
        grid.removeAll();
        List<BoardSound> sounds = control.sounds();
        for (BoardSound s : sounds) {
            Card card = old.get(s.id());
            grid.add(card != null && card.sound.equals(s) ? card : new Card(s));
        }
        tabs();
        String text = control.status();
        status.setText(!text.isEmpty() ? text : sounds.isEmpty() ? " " : control.isShared() ? "Everybody in your channel hears these. How loud they are for you: settings of Shadow." : "Point at a sound to change it. Keys: TeamSpeak's hotkey settings.");
        status.setToolTipText(text.isEmpty() ? null : text);
        grid.revalidate();
        repaint();
    }

    /** Only on a Shadow server that has sounds for everybody. */
    private void tabs() {
        String server = control.server();
        boolean shared = control.isShared();
        add.setVisible(control.mayEdit());
        volumes.setVisible(!shared);
        String now = server + (shared ? "+" : "-");
        if (!now.equals(shownTabs)) {
            shownTabs = now;
            closeEditor();
            tabs.removeAll();
            if (!server.isEmpty()) {
                tabs.add(new Look.Flat("My sounds", !shared, () -> control.share(false)));
                tabs.add(javax.swing.Box.createHorizontalStrut(6));
                tabs.add(new Look.Flat(server.length() > 30 ? server.substring(0, 29) + "\u2026" : server, shared, () -> control.share(true)));
            }
            tabs.revalidate();
        }
    }

    /** One of the server. */
    private void change(BoardSound sound) {
        Object name = javax.swing.JOptionPane.showInputDialog(this, "Name of the sound, for everybody", "Rename", javax.swing.JOptionPane.PLAIN_MESSAGE, null, null, sound.name());
        if (name != null && !name.toString().isBlank()) {
            control.rename(sound, name.toString().strip());
        }
    }

    private void delete(BoardSound sound) {
        JLabel question = new JLabel("Delete \"" + sound.name() + "\" for everybody on the server?");
        question.putClientProperty("html.disable", Boolean.TRUE);
        if (javax.swing.JOptionPane.showConfirmDialog(this, question, "Delete", javax.swing.JOptionPane.OK_CANCEL_OPTION, javax.swing.JOptionPane.PLAIN_MESSAGE) == javax.swing.JOptionPane.OK_OPTION) {
            control.remove(sound);
        }
    }

    private void animate() {
        if (++looks % 30 == 0 && add.isVisible() != control.mayEdit()) { // somebody changed the permissions of the user
            refresh();
        }
        for (Component c : grid.getComponents()) {
            if (c instanceof Card card) {
                card.animate(control.progress(card.sound.id()));
            }
        }
    }

    private void choose() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Add sounds");
        chooser.setFileFilter(new FileNameExtensionFilter("Sounds (MP3, WAV)", SoundFile.ENDINGS.toArray(String[]::new)));
        chooser.setMultiSelectionEnabled(true);
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            control.add(Stream.of(chooser.getSelectedFiles()).map(File::toPath).toList());
        }
    }

    void edit(BoardSound sound) {
        closeEditor();
        editor = new Editor(sound, control, this::closeEditor);
        south.add(editor, BorderLayout.CENTER);
        revalidate();
        repaint();
        editor.focusName();
    }

    private void closeEditor() {
        if (editor != null) {
            south.remove(editor);
            editor = null;
            revalidate();
            repaint();
        }
    }

    private static JPanel volume(String text, Setting<Integer> setting) {
        Look.Slim slider = new Look.Slim(0, 100, setting.get());
        slider.setToolTipText(text + ": " + setting.get() + " %");
        slider.addChangeListener(e -> {
            slider.setToolTipText(text + ": " + slider.getValue() + " %");
            if (!slider.getValueIsAdjusting()) {
                setting.set(slider.getValue());
            }
        });
        setting.onChange(v -> SwingUtilities.invokeLater(() -> {
            if (!slider.getValueIsAdjusting() && slider.getValue() != v) {
                slider.setValue(v);
            }
        }));
        JPanel p = new JPanel(new BorderLayout(6, 0));
        p.setOpaque(false);
        p.add(new JLabel(text), BorderLayout.WEST);
        p.add(slider, BorderLayout.CENTER);
        return p;
    }

    /** One sound: its name, its length and what it looks like. */
    final class Card extends JButton {
        private static final long serialVersionUID = 1L;
        private static final int PAD = 11;
        private static final double CORNER = Look.CORNER;

        private final transient BoardSound sound;
        private double progress = -1;
        /** 0 to 1: how far the card has moved to its look under the mouse. */
        private double glow;

        Card(BoardSound sound) {
            this.sound = sound;
            putClientProperty("html.disable", Boolean.TRUE); // names come from files
            setToolTipText(null);
            getAccessibleContext().setAccessibleName(sound.name());
            setOpaque(false);
            setContentAreaFilled(false);
            setRolloverEnabled(true);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addActionListener(e -> {
                Point p = getMousePosition();
                boolean byMouse = e.getModifiers() != 0 && p != null;
                if (byMouse && dots().contains(p) && control.mayEdit()) {
                    if (control.isShared()) {
                        menu(p);
                    } else {
                        edit(sound);
                    }
                } else {
                    control.press(sound.id());
                }
            });
            addMouseListener(new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent e) {
                    menu(e);
                }

                @Override
                public void mouseReleased(MouseEvent e) {
                    menu(e);
                }
            });
        }

        @Override
        public void updateUI() {
            setUI(new BasicButtonUI());
            setBorder(BorderFactory.createEmptyBorder());
        }

        private Rectangle dots() {
            return new Rectangle(getWidth() - 34, 0, 34, 30);
        }

        private void menu(MouseEvent e) {
            if (e.isPopupTrigger() && control.mayEdit()) {
                menu(e.getPoint());
            }
        }

        private void menu(Point at) {
            JPopupMenu m = new JPopupMenu();
            if (control.isShared()) {
                m.add("Rename...").addActionListener(a -> change(sound));
                m.add("Delete...").addActionListener(a -> delete(sound));
                m.show(this, at.x, at.y);
                return;
            }
            m.add("Change or remove").addActionListener(a -> edit(sound));
            m.add("Move left").addActionListener(a -> control.move(sound.id(), -1));
            m.add("Move right").addActionListener(a -> control.move(sound.id(), 1));
            if (control.mayPublish()) {
                m.add("Give to the server").addActionListener(a -> control.publish(sound));
            }
            m.show(this, at.x, at.y);
        }

        void animate(double now) {
            double target = getModel().isRollover() ? 1 : 0;
            double next = Math.abs(target - glow) < 0.02 ? target : glow + (target - glow) * 0.3;
            if (next != glow || now != progress) {
                glow = next;
                progress = now;
                repaint();
            }
        }

        void preview(double glow, double progress) {
            this.glow = glow;
            this.progress = progress;
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = Look.smooth(g);
            boolean playing = progress >= 0;
            boolean changing = editor != null && editor.sound.id().equals(sound.id());
            Color accent = Look.accent(sound.color());
            Color card = Look.mix(Look.card(), Look.text(), Look.plain() ? 0 : glow * 0.04 + (getModel().isPressed() ? 0.06 : 0));
            g2.setColor(card);
            g2.fill(Look.round(0, 0, getWidth(), getHeight(), CORNER));
            if (sound.color() > 0) { // the user's colour, as a mark at the edge
                java.awt.Shape all = g2.getClip();
                g2.clipRect(0, 0, 3, getHeight());
                g2.setColor(accent);
                g2.fill(Look.round(0, 0, getWidth(), getHeight(), CORNER));
                g2.setClip(all);
            }
            boolean marked = playing || changing || isFocusOwner();
            Look.ring(g2, this, marked ? accent : Look.mix(Look.line(), Look.text(), glow * 0.2), playing || changing ? 1.5 : 1, CORNER);

            Wave wave = control.wave(sound.id());
            int right = getWidth() - PAD;
            g2.setFont(Look.small(this));
            FontMetrics m = g2.getFontMetrics();
            int base = PAD + m.getAscent();
            if (glow > 0.3 && control.mayEdit()) {
                g2.setColor(Look.text());
                for (int i = 0; i < 3; i++) {
                    g2.fill(new java.awt.geom.Ellipse2D.Double(right - 13 + i * 5, base - m.getAscent() / 2.0 - 0.5, 3, 3));
                }
                right -= 20;
            } else if (wave != null) {
                double length = (sound.to() > 0 ? Math.min(sound.to(), wave.seconds()) : wave.seconds()) - sound.from();
                String time = Look.time(length);
                g2.setColor(Look.mix(card, Look.text(), 0.6));
                g2.drawString(time, right - m.stringWidth(time), base);
                right -= m.stringWidth(time) + 8;
            }
            g2.setFont(Look.bold(this));
            g2.setColor(Look.text());
            g2.drawString(Look.shorten(sound.name(), g2.getFontMetrics(), right - PAD), PAD, base);

            int top = base + m.getDescent() + 7;
            int height = getHeight() - top - PAD;
            int width = getWidth() - 2 * PAD;
            int count = Math.max(8, width / 3);
            float[] bars = wave == null ? new float[count] : wave.bars(sound.from(), sound.to(), count);
            Color calm = Look.mix(card, Look.text(), playing ? 0.25 : 0.38 + glow * 0.15);
            Look.bars(g2, bars, PAD, top, width, height, playing ? progress : -1, accent, calm);
            g2.dispose();
        }
    }

    /** As many equal columns as fit. */
    private final class Grid extends JPanel implements Scrollable, LayoutManager {
        private static final long serialVersionUID = 1L;
        private static final int GAP = 8;

        Grid() {
            super(null);
            setLayout(this);
            setOpaque(false);
            addComponentListener(new ComponentAdapter() {
                @Override
                public void componentResized(ComponentEvent e) {
                    revalidate(); // the height depends on the width
                }
            });
        }

        @Override
        protected void paintComponent(Graphics g) {
            if (getComponentCount() > 0) {
                return;
            }
            Graphics2D g2 = Look.smooth(g);
            g2.setColor(Look.line());
            g2.setStroke(new BasicStroke(1, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1, new float[] {4, 4}, 0));
            g2.draw(Look.round(1, 1, getWidth() - 2, getHeight() - 2, Look.CORNER));
            g2.setColor(Look.quiet());
            String text = control.mayEdit() ? "Drop MP3 or WAV files here" : "There are no sounds on this server yet";
            g2.drawString(text, (getWidth() - g2.getFontMetrics().stringWidth(text)) / 2, getHeight() / 2);
            g2.dispose();
        }

        private int columns() {
            return Math.max(1, (getWidth() + GAP) / (getFontMetrics(getFont()).charWidth('n') * 22 + GAP));
        }

        private int rowHeight() {
            return getFontMetrics(getFont()).getHeight() + 50;
        }

        @Override
        public Dimension preferredLayoutSize(Container parent) {
            int rows = (getComponentCount() + columns() - 1) / columns();
            return new Dimension(200, Math.max(0, rows * (rowHeight() + GAP) - GAP));
        }

        @Override
        public Dimension minimumLayoutSize(Container parent) {
            return new Dimension(0, 0);
        }

        @Override
        public void layoutContainer(Container parent) {
            int columns = columns();
            int width = (getWidth() - GAP * (columns - 1)) / columns;
            for (int i = 0; i < getComponentCount(); i++) {
                getComponent(i).setBounds(i % columns * (width + GAP), i / columns * (rowHeight() + GAP), width, rowHeight());
            }
        }

        @Override
        public void addLayoutComponent(String name, Component c) {}

        @Override
        public void removeLayoutComponent(Component c) {}

        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        @Override
        public int getScrollableUnitIncrement(Rectangle visible, int orientation, int direction) {
            return 20;
        }

        @Override
        public int getScrollableBlockIncrement(Rectangle visible, int orientation, int direction) {
            return visible.height;
        }

        @Override
        public boolean getScrollableTracksViewportWidth() {
            return true;
        }

        @Override
        public boolean getScrollableTracksViewportHeight() {
            return getComponentCount() == 0; // the hint fills the window
        }
    }

    private final class FileDrop extends TransferHandler {
        private static final long serialVersionUID = 1L;

        @Override
        public boolean canImport(TransferSupport support) {
            return control.mayEdit() && support.isDataFlavorSupported(DataFlavor.javaFileListFlavor);
        }

        @Override
        @SuppressWarnings("unchecked")
        public boolean importData(TransferSupport support) {
            try {
                List<File> files = (List<File>) support.getTransferable().getTransferData(DataFlavor.javaFileListFlavor);
                control.add(files.stream().map(File::toPath).toList());
                return true;
            } catch (Exception e) {
                return false;
            }
        }
    }
}
