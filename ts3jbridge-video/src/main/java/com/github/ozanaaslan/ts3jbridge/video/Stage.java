package com.github.ozanaaslan.ts3jbridge.video;

import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.awt.AWTEvent;
import java.awt.AlphaComposite;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GradientPaint;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.LayoutManager;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.awt.event.AWTEventListener;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.geom.Point2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.JCheckBoxMenuItem;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JLayeredPane;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

/**
 * All videos the user watches, in one place. Several are shown side by side, or one large with the others small beside
 * it. A right click opens a menu, a double click fills the screen. All of it can move into a window of its own.
 * Everything here is on the Swing thread.
 */
final class Stage extends JPanel {

    private static final long serialVersionUID = 1L;
    private static final int HIDE = 2500; // milliseconds without a movement
    private static final int TICK = 30;
    private static final int GLIDE = 16; // while somebody points
    private static final int CLICK = 350; // longer is pointing
    private static final int TWICE = 260;

    interface Control {
        void leave(Person who);

        void volume(Person who, double volume);

        /** The user points there; null: not any more. */
        void point(Person who, Point2D at, Pointers.Kind kind);

        boolean is(String setting);

        void set(String setting, boolean on);

        /** For the next video. */
        void usualVolume(double volume);

        double usualVolume();

        /** Whether the place inside TeamSpeak is needed. */
        void docked(boolean on);

        /** Where the window was, null if there was none yet. */
        Rectangle place();

        void place(Rectangle last);
    }

    /** Settings, with what they are at first. */
    static final String HEAR_ALL = "hear-all"; // off
    static final String POINT = "point"; // on
    static final String HELP = "help"; // off
    static final String OWN = "own-window"; // off

    private final class Tile {
        final Person who;
        final String name;
        final Screen screen;
        boolean sound;
        double volume;
        boolean muted;
        int colour = -1; // less than 0: pointing is not allowed
        Point2D at;
        Pointers.Kind kind = Pointers.Kind.LOOKS;
        boolean sent = true;

        Tile(Person who, String name, Screen screen) {
            this.who = who;
            this.name = name;
            this.screen = screen;
        }
    }

    private final transient Control control;
    private final Map<Person, Tile> tiles = new LinkedHashMap<>();
    private final JPanel all = new JPanel(new BorderLayout()); // here or in the window
    private final Cover cover = new Cover();
    private final JPanel area = new JPanel(new Arrange());
    private final Bar bar = new Bar();
    private final JLabel away = new JLabel("Shown in full screen", javax.swing.SwingConstants.CENTER);
    private final Timer timer = new Timer(TICK, e -> tick());
    private transient Tile chosen;
    private boolean large; // the chosen one, if there are several
    private boolean largeBefore;
    private JFrame full;
    private JFrame own;
    private transient AWTEventListener watcher; // null while there is nothing to see
    private transient Point last;
    private long moved;
    private double ticked;
    private JPopupMenu menu;

    Stage(Control control) {
        super(new BorderLayout());
        this.control = control;
        area.setBackground(Look.STAGE);
        away.setOpaque(true);
        away.setBackground(Look.STAGE);
        away.setForeground(Color.GRAY);
        cover.add(area, JLayeredPane.DEFAULT_LAYER);
        cover.add(bar, JLayeredPane.PALETTE_LAYER);
        all.add(cover, BorderLayout.CENTER);
        add(all, BorderLayout.CENTER);
        setPreferredSize(new Dimension(560, 360));
    }

    // ---- the videos

    /** A new one, or one that goes on with something else. */
    Screen show(Person who, String name, int width, int height, boolean sound) {
        Tile t = tiles.get(who);
        if (t == null) {
            t = new Tile(who, name, new Screen(width, height));
            t.volume = control.usualVolume();
            tiles.put(who, t);
            listen(t);
            area.add(t.screen);
            chosen = t;
            watch(true);
        } else {
            t.screen.size(width, height);
        }
        t.sound = sound;
        t.colour = -1;
        t.screen.pointers.clear();
        if (tiles.size() == 1 && own == null && control.is(OWN)) {
            popOut();
        }
        update();
        return t.screen;
    }

    void remove(Person who) {
        Tile t = tiles.remove(who);
        if (t == null) {
            return;
        }
        area.remove(t.screen);
        if (chosen == t) {
            chosen = tiles.isEmpty() ? null : tiles.values().iterator().next();
            large &= tiles.size() > 1;
        }
        if (tiles.isEmpty()) {
            closeFull();
            watch(false);
            timer.stop();
        }
        update();
    }

    /** Whether the user may point there, and with which colour; less than 0: no. */
    void pointing(Person who, int colour) {
        Tile t = tiles.get(who);
        if (t != null) {
            t.colour = colour;
            if (colour < 0) {
                t.screen.pointers.clear();
                t.screen.repaint();
            }
            update();
        }
    }

    /** Somebody points. @param at null: not any more */
    void pointer(Person on, int who, String name, int colour, Point2D at, Pointers.Kind kind) {
        Tile t = tiles.get(on);
        if (t != null && t.colour >= 0) {
            if (at == null) {
                t.screen.pointers.gone(who, Sync.now());
            } else {
                t.screen.pointers.move(who, name, colour, at.getX(), at.getY(), kind, Sync.now());
            }
            timer.start();
        }
    }

    double volume(Person who) {
        Tile t = tiles.get(who);
        return t == null ? 0 : heard(t);
    }

    private double heard(Tile t) {
        return t.muted || t != chosen && !control.is(HEAR_ALL) ? 0 : t.volume;
    }

    private void update() {
        boolean several = tiles.size() > 1;
        for (Tile t : tiles.values()) {
            control.volume(t.who, heard(t));
            t.screen.label(several ? t.name + (t.sound && heard(t) == 0 ? "  (no sound)" : "") : null, several && t == chosen && !(full != null && large));
            t.screen.setVisible(full == null || !several || !large || t == chosen);
        }
        if (own != null) {
            own.setTitle(tiles.size() == 1 && chosen != null ? "Video of " + chosen.name : "Videos");
        }
        bar.update();
        area.revalidate();
        area.repaint();
    }

    private void choose(Tile t) {
        chosen = t;
        update();
    }

    private void large(boolean on) {
        large = on;
        update();
    }

    private void listen(Tile t) {
        MouseAdapter mouse = new MouseAdapter() {
            private Point down; // null: this will not be a click
            private long since;
            private Timer mark;

            @Override
            public void mousePressed(MouseEvent e) {
                boolean only = chosen != t; // then the click was meant for that
                if (only) {
                    choose(t);
                }
                popup(e);
                if (SwingUtilities.isLeftMouseButton(e) && !e.isPopupTrigger()) {
                    down = only ? null : e.getPoint();
                    since = System.nanoTime();
                    point(t, t.screen.on(e.getPoint()), Pointers.Kind.POINTS);
                }
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                popup(e);
                if (!SwingUtilities.isLeftMouseButton(e)) {
                    return;
                }
                point(t, t.screen.on(e.getPoint()), Pointers.Kind.LOOKS);
                Point2D at = down == null ? null : t.screen.on(down);
                if (at != null && System.nanoTime() - since < CLICK * 1_000_000L && down.distance(e.getPoint()) < 6 && e.getClickCount() < 2) {
                    mark = new Timer(TWICE, x -> mark(t, at)); // unless it becomes a double click, for the full screen
                    mark.setRepeats(false);
                    mark.start();
                }
            }

            private void popup(MouseEvent e) {
                if (e.isPopupTrigger()) {
                    choose(t);
                    menu(t).show(t.screen, e.getX(), e.getY());
                }
            }

            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && e.getButton() == MouseEvent.BUTTON1) {
                    if (mark != null) {
                        mark.stop();
                    }
                    toggleFull();
                }
            }

            @Override
            public void mouseMoved(MouseEvent e) {
                point(t, t.screen.on(e.getPoint()), Pointers.Kind.LOOKS);
            }

            @Override
            public void mouseDragged(MouseEvent e) {
                point(t, t.screen.on(e.getPoint()), SwingUtilities.isLeftMouseButton(e) ? Pointers.Kind.POINTS : Pointers.Kind.LOOKS);
            }

            @Override
            public void mouseExited(MouseEvent e) {
                point(t, null, Pointers.Kind.LOOKS);
            }
        };
        t.screen.addMouseListener(mouse);
        t.screen.addMouseMotionListener(mouse);
    }

    // ---- pointing

    private void point(Tile t, Point2D at, Pointers.Kind kind) {
        if (t.colour < 0 || !control.is(POINT) || at == null && t.at == null) {
            return;
        }
        t.at = at;
        t.kind = kind;
        t.sent = false;
        if (at != null) {
            t.screen.pointers.move(-1, null, t.colour, at.getX(), at.getY(), kind, Sync.now());
        } else {
            t.screen.pointers.gone(-1, Sync.now());
        }
        timer.start();
    }

    /** So that everybody can talk about the same place. */
    private void mark(Tile t, Point2D at) {
        if (t.colour >= 0 && control.is(POINT) && tiles.get(t.who) == t) {
            control.point(t.who, at, Pointers.Kind.MARKS);
            t.screen.pointers.move(-1, null, t.colour, at.getX(), at.getY(), Pointers.Kind.MARKS, Sync.now());
            timer.start();
        }
    }

    private void tick() {
        double now = Sync.now();
        boolean busy = full != null || bar.isVisible();
        boolean glides = false;
        boolean due = now - ticked > TICK - 6;
        if (due) {
            ticked = now;
        }
        for (Tile t : tiles.values()) {
            busy |= !t.sent;
            if (!t.sent && due) {
                t.sent = true;
                control.point(t.who, t.at, t.kind);
            }
            glides |= t.screen.point(now);
        }
        busy |= glides;
        if (due) {
            hideOrShow();
        }
        timer.setDelay(glides ? GLIDE : TICK);
        if (!busy) {
            timer.stop();
            tiles.values().forEach(t -> t.screen.repaint()); // the last trail
        }
    }

    // ---- full screen

    private void toggleFull() {
        if (full != null) {
            closeFull();
            return;
        }
        if (chosen == null) {
            return;
        }
        GraphicsConfiguration where = all.getGraphicsConfiguration();
        JFrame f = new JFrame(where);
        f.setUndecorated(true);
        f.setAlwaysOnTop(true);
        largeBefore = large;
        large = tiles.size() > 1;
        all.remove(cover);
        all.add(away, BorderLayout.CENTER);
        all.revalidate();
        all.repaint();
        JPanel whole = new JPanel(new BorderLayout());
        whole.add(cover, BorderLayout.CENTER);
        f.setContentPane(whole);
        key(whole, KeyEvent.VK_ESCAPE, this::closeFull);
        key(whole, KeyEvent.VK_F, this::closeFull);
        key(whole, KeyEvent.VK_M, () -> mute(chosen, !chosen.muted));
        if (where != null) {
            f.setBounds(where.getBounds());
        }
        full = f;
        wake();
        update();
        f.setVisible(true);
        timer.start();
    }

    private static void key(JComponent on, int key, Runnable what) {
        on.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(key, 0), "key" + key);
        on.getActionMap().put("key" + key, new AbstractAction() {
            private static final long serialVersionUID = 1L;

            @Override
            public void actionPerformed(ActionEvent e) {
                what.run();
            }
        });
    }

    /** The controls are there while the mouse moves over the videos. */
    private void watch(boolean on) {
        if (on && watcher == null) {
            watcher = e -> {
                if (e.getSource() instanceof Component c && SwingUtilities.isDescendingFrom(c, cover)) {
                    Point at = ((MouseEvent) e).getLocationOnScreen();
                    if (e.getID() != MouseEvent.MOUSE_MOVED || !at.equals(last)) { // some systems report the same place again
                        last = at;
                        wake();
                    }
                }
            };
            Toolkit.getDefaultToolkit().addAWTEventListener(watcher, AWTEvent.MOUSE_MOTION_EVENT_MASK | AWTEvent.MOUSE_EVENT_MASK);
            wake();
        } else if (!on && watcher != null) {
            Toolkit.getDefaultToolkit().removeAWTEventListener(watcher);
            watcher = null;
        }
    }

    private void wake() {
        moved = System.nanoTime();
        bar.setVisible(true);
        timer.start();
    }

    private void hideOrShow() {
        boolean stay = System.nanoTime() - moved < HIDE * 1_000_000L || bar.isShowing() && bar.getMousePosition(true) != null || menu != null && menu.isVisible();
        bar.fade(stay);
        Cursor c = stay || full == null ? Cursor.getDefaultCursor() : NONE;
        if (area.getCursor() != c) {
            area.setCursor(c);
        }
    }

    private static final Cursor NONE = Toolkit.getDefaultToolkit().createCustomCursor(new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB), new Point(), "none");

    void closeFull() {
        if (full != null) {
            full.dispose();
            full = null;
            large = largeBefore && tiles.size() > 1;
            area.setCursor(Cursor.getDefaultCursor());
            all.remove(away);
            all.add(cover, BorderLayout.CENTER);
            update();
            all.revalidate();
            all.repaint();
        }
    }

    // ---- a window of its own

    private void toggleOwn() {
        closeFull();
        control.set(OWN, own == null);
        if (own == null) {
            popOut();
        } else {
            closeOwn();
            add(all, BorderLayout.CENTER);
            control.docked(true);
        }
        update();
        revalidate();
        repaint();
    }

    private void popOut() {
        JFrame f = new JFrame(getGraphicsConfiguration());
        f.setIconImage(Look.icon());
        f.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        f.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                if (own == f) {
                    toggleOwn(); // the videos go on inside TeamSpeak
                }
            }
        });
        remove(all);
        f.setContentPane(all);
        f.setMinimumSize(new Dimension(320, 220));
        Rectangle last = control.place();
        if (last != null && seen(last)) {
            f.setBounds(last);
        } else {
            f.setSize(980, 620);
            f.setLocationRelativeTo(null);
        }
        own = f;
        control.docked(false);
        f.setVisible(true);
    }

    /** Whether enough of its title is on a screen: one may have been unplugged. */
    private static boolean seen(Rectangle window) {
        Rectangle title = new Rectangle(window.x, window.y, window.width, 30);
        for (GraphicsDevice d : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
            Rectangle on = d.getDefaultConfiguration().getBounds().intersection(title);
            if (on.width >= 100 && on.height >= 20) {
                return true;
            }
        }
        return false;
    }

    private void closeOwn() {
        if (own != null) {
            if (own.getExtendedState() == JFrame.NORMAL) {
                control.place(own.getBounds());
            }
            JFrame f = own;
            own = null;
            f.setContentPane(new JPanel());
            f.dispose();
        }
    }

    /** Nothing is watched any more. */
    void close() {
        closeFull();
        closeOwn();
        watch(false);
        timer.stop();
    }

    // ---- settings

    private void mute(Tile t, boolean on) {
        t.muted = on;
        update();
    }

    private void volume(Tile t, double volume) {
        t.volume = volume;
        t.muted = false;
        control.usualVolume(volume);
        update();
    }

    private Look.Slim slider(Tile t, boolean over) {
        Look.Slim s = new Look.Slim(0, 100, (int) Math.round(t.volume * 100), over);
        s.addChangeListener(e -> {
            if (s.getValue() != (int) Math.round(t.volume * 100)) {
                volume(t, s.getValue() / 100.0);
            }
        });
        return s;
    }

    JPopupMenu menu(Person who) {
        return menu(tiles.get(who));
    }

    private JPopupMenu menu(Tile t) {
        JPopupMenu m = new JPopupMenu();
        boolean several = tiles.size() > 1;
        JMenuItem title = new JMenuItem(t.name);
        title.putClientProperty("html.disable", true);
        title.setEnabled(false);
        m.add(title);
        if (t.sound) {
            JPanel volume = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
            volume.setOpaque(false);
            JLabel text = new JLabel("Volume");
            text.setForeground(javax.swing.UIManager.getColor("MenuItem.foreground"));
            volume.setBorder(BorderFactory.createEmptyBorder(0, 18, 0, 0));
            volume.add(text);
            volume.add(slider(t, false));
            m.add(volume);
            check(m, "Mute", t.muted, on -> mute(t, on));
        }
        if (several) {
            setting(m, "Hear all videos at once", HEAR_ALL);
        }
        m.addSeparator();
        if (several) {
            check(m, "Show this one large", large, this::large);
        }
        check(m, "Full screen", full != null, on -> toggleFull());
        check(m, "In a window of its own", own != null, on -> toggleOwn());
        check(m, "Fill the space, cut off the edges", t.screen.fills(), t.screen::fill);
        JMenuItem copy = m.add("Copy this picture");
        copy.setEnabled(t.screen.hasPicture());
        copy.addActionListener(e -> copy(t.screen.copy()));
        m.addSeparator();
        if (t.colour >= 0) {
            setting(m, "Show my mouse to everybody who watches", POINT);
        }
        setting(m, "Pass it on to other viewers", HELP);
        m.addSeparator();
        m.add("Stop watching").addActionListener(e -> control.leave(t.who));
        if (several) {
            m.add("Stop watching all").addActionListener(e -> List.copyOf(tiles.keySet()).forEach(control::leave));
        }
        menu = m;
        return m;
    }

    private static void check(JPopupMenu m, String text, boolean on, java.util.function.Consumer<Boolean> what) {
        JCheckBoxMenuItem i = new JCheckBoxMenuItem(text, on);
        i.addActionListener(e -> what.accept(i.isSelected()));
        m.add(i);
    }

    private void setting(JPopupMenu m, String text, String setting) {
        check(m, text, control.is(setting), on -> {
            control.set(setting, on);
            if (!on && setting.equals(POINT)) {
                tiles.values().forEach(t -> {
                    if (t.at != null) {
                        t.at = null;
                        control.point(t.who, null, Pointers.Kind.LOOKS);
                        t.screen.pointers.gone(-1, Sync.now());
                    }
                });
            }
            update();
        });
    }

    private static void copy(BufferedImage picture) {
        if (picture != null) {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new Transferable() {
                @Override
                public DataFlavor[] getTransferDataFlavors() {
                    return new DataFlavor[] {DataFlavor.imageFlavor};
                }

                @Override
                public boolean isDataFlavorSupported(DataFlavor f) {
                    return f.equals(DataFlavor.imageFlavor);
                }

                @Override
                public Object getTransferData(DataFlavor f) throws UnsupportedFlavorException {
                    if (!isDataFlavorSupported(f)) {
                        throw new UnsupportedFlavorException(f);
                    }
                    return picture;
                }
            }, null);
        }
    }

    // ---- the controls, over the videos

    /** The videos everywhere, and the controls over their lower edge. */
    private final class Cover extends JLayeredPane {
        private static final long serialVersionUID = 1L;

        @Override
        public void doLayout() {
            area.setBounds(0, 0, getWidth(), getHeight());
            int h = bar.getPreferredSize().height;
            bar.setBounds(0, getHeight() - h, getWidth(), h);
        }

        @Override
        public Dimension getPreferredSize() {
            return area.getPreferredSize();
        }

        @Override
        public Dimension getMinimumSize() {
            return area.getMinimumSize();
        }
    }

    private final class Bar extends JPanel {
        private static final long serialVersionUID = 1L;
        private static final int SHADE = 26; // above the buttons
        private final JLabel name = new JLabel();
        private final JLabel hint = new JLabel("Click to mark a place, hold to point");
        private final JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        private final JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        private final List<Component> important = new ArrayList<>(); // what stays longest when there is little space
        private float alpha = 1;
        private transient Object showing;

        Bar() {
            super(new BorderLayout(8, 0));
            setOpaque(false);
            left.setOpaque(false);
            right.setOpaque(false);
            name.putClientProperty("html.disable", true);
            name.setFont(Look.bold(name));
            name.setForeground(Color.WHITE);
            hint.setForeground(new Color(255, 255, 255, 180));
            setBorder(BorderFactory.createEmptyBorder(SHADE, 8, 8, 8));
            JPanel middle = new JPanel(new BorderLayout(10, 0));
            middle.setOpaque(false);
            middle.add(name, BorderLayout.WEST);
            middle.add(hint, BorderLayout.CENTER);
            add(left, BorderLayout.WEST);
            add(middle, BorderLayout.CENTER);
            add(right, BorderLayout.EAST);
            addMouseListener(new MouseAdapter() {}); // clicks beside the buttons do not go through
        }

        /** What is above the buttons still belongs to the video. */
        @Override
        public boolean contains(int x, int y) {
            return y >= SHADE - 6 && super.contains(x, y);
        }

        void update() {
            Tile t = chosen;
            if (t == null) {
                return;
            }
            boolean several = tiles.size() > 1;
            Object now = List.of(t.who, t.sound, t.muted, several, large, full != null, own != null);
            name.setText(t.name);
            hint.setVisible(t.colour >= 0 && control.is(POINT));
            if (now.equals(showing)) { // a slider in use must stay
                return;
            }
            showing = now;
            left.removeAll();
            right.removeAll();
            important.clear();
            if (t.sound) {
                left.add(new Look.Over(t.muted ? Symbol.MUTED : Symbol.SOUND, t.muted ? "Unmute" : "Mute", t.muted ? "Unmute" : "Mute", () -> mute(t, !t.muted)));
                left.add(slider(t, true));
            }
            Look.Over grid = new Look.Over(large ? Symbol.ALL : Symbol.LARGE, large ? "Show all" : "Show large", large ? "Show all in the same size" : "Show this one large", () -> large(!large));
            Look.Over out = new Look.Over(own == null ? Symbol.OUT : Symbol.BACK, own == null ? "Pop out" : "Put back", own == null ? "Into a window of its own" : "Back into TeamSpeak", Stage.this::toggleOwn);
            Look.Over whole = new Look.Over(full == null ? Symbol.FULL : Symbol.SMALL, full == null ? "Full screen" : "Exit full screen", full == null ? "Full screen" : "Exit full screen", Stage.this::toggleFull);
            Look.Over more = new Look.Over(Symbol.MORE, "More", "More", () -> {});
            more.addActionListener(e -> {
                JPopupMenu m = menu(t);
                m.show(more, 0, -m.getPreferredSize().height);
            });
            Look.Over leave = new Look.Over(null, "Leave", "Stop watching", () -> control.leave(t.who));
            if (several) {
                right.add(grid);
            }
            if (full == null) {
                right.add(out);
            }
            right.add(whole);
            right.add(more);
            right.add(leave);
            important.addAll(List.of(whole, more, leave, grid, out));
            revalidate();
            repaint();
        }

        /** Without enough space some buttons go. The menu has all of that too. */
        @Override
        public void doLayout() {
            int space = getWidth() - left.getPreferredSize().width - 30;
            for (Component c : important) {
                if (c.getParent() == right) {
                    space -= c.getPreferredSize().width + 4;
                    if (c.isVisible() != space >= 0) {
                        c.setVisible(space >= 0);
                    }
                }
            }
            name.setVisible(space >= name.getPreferredSize().width);
            super.doLayout();
        }

        void fade(boolean in) {
            float to = Math.max(0, Math.min(1, alpha + (in ? 0.2f : -0.08f)));
            if (to != alpha) {
                alpha = to;
                setVisible(alpha > 0);
                repaint();
            }
        }

        @Override
        public void paint(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            if (alpha < 1) {
                g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, alpha));
            }
            super.paint(g2);
            g2.dispose();
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setPaint(new GradientPaint(0, 0, new Color(10, 12, 14, 0), 0, getHeight() * 0.8f, new Color(10, 12, 14, 215)));
            g2.fillRect(0, 0, getWidth(), getHeight());
            g2.dispose();
        }
    }

    // ---- where each video is

    /** Every video as large as possible; or the chosen one, with the others in a strip. */
    static List<Rectangle> arrange(int n, int large, int width, int height) {
        List<Rectangle> all = new ArrayList<>();
        if (n == 0) {
            return all;
        }
        int gap = 6;
        if (large >= 0 && n > 1) {
            boolean beside = width > height * 1.5;
            int most = (beside ? height : width) / (n - 1) - gap;
            int strip = beside ? Math.min(width / 4, most * 16 / 9) : Math.min(height / 4, most * 9 / 16);
            for (int i = 0, k = 0; i < n; i++) {
                if (i == large) {
                    all.add(beside ? new Rectangle(0, 0, width - strip - gap, height) : new Rectangle(0, 0, width, height - strip - gap));
                } else if (beside) {
                    int h = strip * 9 / 16;
                    all.add(new Rectangle(width - strip, k++ * (h + gap), strip, h));
                } else {
                    int w = strip * 16 / 9;
                    all.add(new Rectangle(k++ * (w + gap), height - strip, w, strip));
                }
            }
            return all;
        }
        int best = 1;
        double size = 0;
        for (int columns = 1; columns <= n; columns++) {
            int rows = (n + columns - 1) / columns;
            double s = Math.min((width - gap * (columns - 1)) / (columns * 16.0), (height - gap * (rows - 1)) / (rows * 9.0));
            if (s > size) {
                size = s;
                best = columns;
            }
        }
        int rows = (n + best - 1) / best;
        int h = (height - gap * (rows - 1)) / rows;
        for (int i = 0; i < n; i++) {
            int row = i / best;
            int here = row == rows - 1 ? n - best * (rows - 1) : best; // the last row is as wide as the others
            int w = (width - gap * (here - 1)) / here;
            all.add(new Rectangle(i % best * (w + gap), row * (h + gap), w, h));
        }
        return all;
    }

    private final class Arrange implements LayoutManager {
        @Override
        public void addLayoutComponent(String name, Component c) {}

        @Override
        public void removeLayoutComponent(Component c) {}

        @Override
        public Dimension preferredLayoutSize(Container in) {
            return new Dimension(560, 320);
        }

        @Override
        public Dimension minimumLayoutSize(Container in) {
            return new Dimension(160, 90);
        }

        @Override
        public void layoutContainer(Container in) {
            List<Component> seen = new ArrayList<>();
            int at = -1;
            for (Component c : in.getComponents()) {
                if (c.isVisible()) {
                    if (large && chosen != null && c == chosen.screen) {
                        at = seen.size();
                    }
                    seen.add(c);
                }
            }
            List<Rectangle> places = arrange(seen.size(), at, in.getWidth(), in.getHeight());
            for (int i = 0; i < places.size(); i++) {
                seen.get(i).setBounds(places.get(i));
            }
        }
    }
}
