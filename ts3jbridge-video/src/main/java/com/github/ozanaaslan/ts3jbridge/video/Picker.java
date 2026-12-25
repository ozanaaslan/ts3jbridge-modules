package com.github.ozanaaslan.ts3jbridge.video;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Dimension;
import java.awt.EventQueue;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridLayout;
import java.awt.RenderingHints;
import java.awt.event.ActionEvent;
import java.awt.geom.RoundRectangle2D;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.swing.AbstractButton;
import javax.swing.BorderFactory;
import javax.swing.ButtonGroup;

import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JToggleButton;
import javax.swing.SwingUtilities;
import javax.swing.plaf.basic.BasicToggleButtonUI;

/** Chooses what to share, or shows what is being shared. Swing thread only. */
final class Picker extends JPanel {

    private static final long serialVersionUID = 1L;

    interface Control {
        /** Loads on another thread and calls {@link Picker#show} on the Swing thread. */
        void load(Picker to);

        void share(Source source, Quality quality, boolean sound);

        void stop();

        /** Goes on with other settings. */
        void change(Quality quality);

        /** Whether viewers may point with their mouse. */
        void pointing(boolean on);

        void onlyFriends(boolean only);

        void let(String uid, boolean watch);

        /** Sends test data, then calls {@link Picker#measured} on the Swing thread. */
        void measure(Picker to);
    }

    private final transient Control control;
    private final CardLayout cards = new CardLayout();
    private final JPanel choose = new JPanel(new BorderLayout(0, 12));
    private final Map<Source.Kind, JPanel> grids = new EnumMap<>(Source.Kind.class);
    private final Map<Source.Kind, JToggleButton> tabs = new EnumMap<>(Source.Kind.class);
    private final CardLayout kinds = new CardLayout();
    private final JPanel kindCards = new JPanel(kinds);
    private final ButtonGroup chosen = new ButtonGroup();
    private final QualityPanel quality;
    private final QualityPanel running;
    private final Look.Flat apply;
    private final Look.Flat check;
    private final PeoplePanel people;
    private double megabits; // of the upload; 0 if it was not measured
    private int most = Integer.MAX_VALUE; // kbit/s that a Shadow server passes on, or no limit
    private boolean asked;
    private boolean measuring;
    private boolean onAir;
    private boolean choosesPeople;
    private final Look.Toggle sound = new Look.Toggle("Share the sound too", true);
    private final Look.Toggle points = pointing();
    private final Look.Toggle pointsLive = pointing();
    private final Look.Flat go;
    private final JLabel sharing = new JLabel("");
    private final JLabel viewers = new JLabel("");
    private final JLabel flow = new JLabel(" ");
    private final JLabel note = new JLabel(" ");
    private final JLabel hardware = new JLabel("Checking what your hardware can do...");
    private transient Source source;
    private Source.Kind kind = Source.Kind.SCREEN;

    Picker(Control control, Quality before) {
        super(null);
        this.control = control;
        setLayout(cards);
        setBorder(BorderFactory.createEmptyBorder(14, 14, 14, 14));
        people = new PeoplePanel(() -> people(false), control::onlyFriends, control::let);
        quality = new QualityPanel(before, this::note);
        running = new QualityPanel(before, this::note);
        check = new Look.Flat("Check my upload", false, () -> {
            measuring = asked;
            asked = !asked; // the first click only says what happens
            note();
            if (measuring) {
                control.measure(this);
            }
        });
        apply = new Look.Flat("Apply", false, () -> control.change(running.quality()));
        go = new Look.Flat("Go Live", true, () -> {
            running.set(quality.quality());
            control.pointing(points.isSelected());
            pointsLive.setSelected(points.isSelected());
            control.share(source, quality.quality(), withSound());
        });
        JPanel top = new JPanel(new BorderLayout());
        Look.Card left = new Look.Card(new FlowLayout(FlowLayout.LEFT, 2, 3));
        ButtonGroup group = new ButtonGroup();
        for (Source.Kind k : Source.Kind.values()) {
            JToggleButton b = new Tab(switch (k) {
                case SCREEN -> "Screens";
                case WINDOW -> "Windows";
                case CAMERA -> "Cameras";
            });
            b.addActionListener(e -> tab(k));
            group.add(b);
            tabs.put(k, b);
            left.add(b);
            JPanel grid = new JPanel(new GridLayout(0, 2, 10, 10));
            JPanel hold = new JPanel(new BorderLayout());
            hold.add(grid, BorderLayout.NORTH);
            JScrollPane scroll = new JScrollPane(hold, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
            scroll.setBorder(null);
            scroll.getVerticalScrollBar().setUnitIncrement(24);
            Look.slimScrollBar(scroll.getVerticalScrollBar());
            grids.put(k, grid);
            kindCards.add(scroll, k.name());
        }
        top.add(left, BorderLayout.WEST);
        top.add(new Look.Flat("Refresh", false, this::refresh), BorderLayout.EAST);
        choose.add(top, BorderLayout.NORTH);
        choose.add(kindCards, BorderLayout.CENTER);
        sound.addActionListener(e -> note());
        note.setForeground(Look.quiet());
        note.setFont(Look.small(note));
        hardware.setForeground(Look.quiet());
        hardware.setFont(Look.small(hardware));
        JPanel last = new JPanel(new BorderLayout(10, 0));
        last.add(hardware, BorderLayout.CENTER);
        last.add(buttons(new Look.Flat("Who Can Watch", false, () -> people(true)), go), BorderLayout.EAST);
        choose.add(under(12, card(under(10, quality, row(sound, check), points, note)), last), BorderLayout.SOUTH);
        add(choose, "choose");

        sharing.setFont(Look.bold(sharing).deriveFont(sharing.getFont().getSize2D() + 3));
        viewers.putClientProperty("html.disable", true); // names
        flow.setForeground(Look.quiet());
        flow.putClientProperty("html.disable", true);
        pointsLive.addActionListener(e -> control.pointing(pointsLive.isSelected()));
        JPanel pill = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        pill.setOpaque(false);
        pill.add(new Live());
        Look.Card state = card(under(10, pill, sharing, viewers, flow, pointsLive,
                buttons(new Look.Flat("Who Can Watch", false, () -> people(true)), new Look.Flat("Stop Sharing", true, Look.RED, control::stop))));
        state.setBorder(BorderFactory.createEmptyBorder(18, 20, 18, 20));
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        right.setOpaque(false);
        right.add(apply);
        JPanel live = new JPanel(new BorderLayout());
        live.add(under(12, state, card(under(10, running, right))), BorderLayout.NORTH);
        add(live, "live");
        add(people, "people");
        tab(Source.Kind.SCREEN);
        note();
    }

    /** Off for every new video: the user has to want it. */
    private static Look.Toggle pointing() {
        Look.Toggle box = new Look.Toggle("Viewers may point with their mouse", false);
        box.setToolTipText("They cannot click anything on your computer. Everybody sees their mouse with the name, and what they point at or mark"
                + (Tools.LINUX ? ", except you: on Linux it is not shown on your own screen" : ", you too, on your own screen"));
        return box;
    }

    /** It was changed somewhere else. */
    void pointing(boolean on) {
        pointsLive.setSelected(on);
        if (!on) {
            points.setSelected(false);
        }
    }

    private boolean withSound() {
        return sound.isEnabled() && sound.isSelected();
    }

    private void note() {
        if (go == null) {
            return; // still being built
        }
        check.setEnabled(!measuring);
        check.setText(asked ? "Start" : "Check my upload");
        Quality q = quality.quality();
        boolean exact = q.compression() == Compression.LOSSLESS;
        String text = exact ? "A still screen needs hardly any upload, a moving one very much." : q.automatic() ? "Follows the connections of your viewers."
                : String.format(Locale.ROOT, "Each viewer needs about %.1f Mbit/s of your upload.", q.needs(withSound()) / 1000.0);
        if (most == 0) {
            text = "You may not share a video on this server.";
        } else if (most < Integer.MAX_VALUE) {
            Quality real = q.within(most);
            text = String.format(Locale.ROOT, "You send about %.1f Mbit/s, once for all viewers.", Math.min(most, real.needs(withSound())) / 1000.0)
                    + (exact ? " Lossless needs a direct connection, so this will be H.264." : real.kilobits() < q.kilobits() ? " The server allows no more." : "");
        }
        if (measuring) {
            text = "Measuring for " + Upload.SECONDS + " seconds...";
        } else if (asked) {
            text = "Sends random data to " + Upload.WHERE + ", which sees your IP address.";
        } else if (megabits < 0) {
            text = "The upload could not be measured, see the log.";
        } else if (megabits > 0 && !exact && most == Integer.MAX_VALUE) {
            int n = q.viewers(megabits, withSound());
            text += String.format(Locale.ROOT, megabits < 10 ? " You have %.1f: " : " You have %.0f: ", megabits)
                    + (n == 0 ? "too little, choose less." : n == 1 ? "enough for 1 viewer." : "enough for " + n + " viewers.");
        }
        note.setText(text);
    }

    /** @param kilobits what the server lets the user send, 0 for nothing; more than anybody needs if all are connected directly */
    void most(int kilobits) {
        if (kilobits != most) {
            most = kilobits;
            note();
        }
    }

    /** @param megabits less than 0 if it did not work */
    void measured(double megabits) {
        measuring = false;
        this.megabits = megabits;
        note();
    }

    private void people(boolean on) {
        choosesPeople = on;
        cards.show(this, on ? "people" : onAir ? "live" : "choose");
    }

    void people(boolean onlyFriends, List<PeoplePanel.Row> rows) {
        people.show(onlyFriends, rows);
    }

    /** @param can what this computer can make, and a line about its hardware */
    void hardware(java.util.Set<Compression> can, String about) {
        quality.available(can);
        running.available(can);
        go.setToolTipText(about);
        hardware.setText(about);
    }

    void flow(String text) {
        flow.setText(text);
    }

    private void tab(Source.Kind k) {
        kind = k;
        tabs.get(k).setSelected(true);
        kinds.show(kindCards, k.name());
        pick(null);
    }

    private void pick(Source s) {
        source = s;
        if (s == null) {
            chosen.clearSelection();
        }
        go.setEnabled(s != null);
        sound.setEnabled(kind != Source.Kind.CAMERA);
        note();
        sound.setText(kind == Source.Kind.WINDOW ? "Share the sound of this window's program" : "Share the sound of the computer");
        repaint();
    }

    void refresh() {
        grids.values().forEach(g -> {
            g.removeAll();
            g.add(quiet("Looking..."));
        });
        revalidate();
        pick(null);
        control.load(this);
    }

    /** @param all null if it did not work */
    void show(List<Source> all) {
        List<Source> list = all == null ? new ArrayList<>() : all;
        for (Source.Kind k : Source.Kind.values()) {
            JPanel grid = grids.get(k);
            grid.removeAll();
            for (Source s : list) {
                if (s.kind() == k) {
                    Tile t = new Tile(s);
                    t.addActionListener((ActionEvent e) -> pick(s));
                    chosen.add(t);
                    grid.add(t);
                }
            }
            if (grid.getComponentCount() == 0) {
                grid.add(quiet(all == null ? "This did not work, see the log." : "Nothing found."));
            }
            grid.revalidate();
        }
        repaint();
    }

    /** @param what null: not sharing */
    void live(String what, String who) {
        if (what != null) {
            sharing.setText(what);
            viewers.setText(who);
        }
        onAir = what != null;
        if (!choosesPeople) {
            people(false);
        }
    }

    private static JLabel quiet(String text) {
        JLabel l = new JLabel(text);
        l.setForeground(Look.quiet());
        return l;
    }

    /** Several things under each other, over the whole width. */
    private static JPanel under(int gap, java.awt.Component... all) {
        JPanel p = new JPanel(new java.awt.GridBagLayout());
        p.setOpaque(false);
        java.awt.GridBagConstraints c = new java.awt.GridBagConstraints();
        c.gridx = 0;
        c.weightx = 1;
        c.fill = java.awt.GridBagConstraints.HORIZONTAL;
        for (java.awt.Component x : all) {
            p.add(x, c);
            c.insets = new java.awt.Insets(gap, 0, 0, 0);
        }
        return p;
    }

    private static JPanel row(java.awt.Component west, java.awt.Component east) {
        JPanel p = new JPanel(new BorderLayout(12, 0));
        p.setOpaque(false);
        p.add(west, BorderLayout.CENTER);
        p.add(east, BorderLayout.EAST);
        return p;
    }

    private static JPanel buttons(java.awt.Component... all) {
        JPanel p = new JPanel(new GridLayout(1, 0, 8, 0));
        p.setOpaque(false);
        for (java.awt.Component x : all) {
            p.add(x);
        }
        return p;
    }

    private static Look.Card card(java.awt.Component inside) {
        Look.Card c = new Look.Card(new BorderLayout());
        c.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));
        c.add(inside, BorderLayout.CENTER);
        return c;
    }

    /** Red with "LIVE", as everywhere. */
    private static final class Live extends JLabel {
        private static final long serialVersionUID = 1L;

        Live() {
            super("LIVE");
            setForeground(java.awt.Color.WHITE);
            setFont(Look.bold(this));
            setBorder(BorderFactory.createEmptyBorder(4, 24, 4, 11));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = Look.smooth(g);
            g2.setColor(Look.RED);
            g2.fill(Look.round(0, 0, getWidth(), getHeight(), getHeight()));
            g2.setColor(java.awt.Color.WHITE);
            g2.fill(Look.round(10, getHeight() / 2.0 - 3.5, 7, 7, 7));
            g2.dispose();
            super.paintComponent(g);
        }
    }

    static void onSwing(Runnable r) {
        if (EventQueue.isDispatchThread()) {
            r.run();
        } else {
            SwingUtilities.invokeLater(r);
        }
    }

    private static class Tab extends JToggleButton {
        private static final long serialVersionUID = 1L;

        Tab(String text) {
            super(text);
            setOpaque(false);
            setContentAreaFilled(false);
            setFocusPainted(false);
        }

        @Override
        public void updateUI() {
            setUI(new BasicToggleButtonUI());
            setBorder(BorderFactory.createEmptyBorder(5, 12, 5, 12));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = Look.smooth(g);
            if (isSelected()) {
                g2.setColor(Look.mix(Look.card(), Look.highlight(), Look.dark() ? 0.4 : 0.2));
                g2.fill(Look.round(0, 0, getWidth(), getHeight(), Look.ROUND - 3));
            }
            g2.dispose();
            setForeground(Look.text());
            super.paintComponent(g);
        }
    }

    /** A picture with its name. */
    private static final class Tile extends JToggleButton {
        private static final long serialVersionUID = 1L;
        private final transient Source source;

        Tile(Source source) {
            this.source = source;
            setPreferredSize(new Dimension(250, 172));
            setContentAreaFilled(false);
            setFocusPainted(false);
            setBorder(null);
            putClientProperty("html.disable", true);
            getAccessibleContext().setAccessibleName(source.title());
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = Look.smooth(g);
            AbstractButton b = this;
            g2.setColor(b.getModel().isRollover() ? Look.mix(Look.card(), Look.text(), 0.06) : Look.card());
            g2.fill(Look.round(0, 0, getWidth(), getHeight(), Look.ROUND));
            int h = getHeight() - 36;
            RoundRectangle2D frame = Look.round(6, 6, getWidth() - 12, h, Look.CORNER);
            g2.setColor(Look.STAGE);
            g2.fill(frame);
            java.awt.Shape all = g2.getClip();
            g2.clip(frame);
            if (source.picture() != null) {
                double scale = Math.max((getWidth() - 12.0) / Source.WIDTH, (double) h / Source.HEIGHT) > 1.25 * Math.min((getWidth() - 12.0) / Source.WIDTH, (double) h / Source.HEIGHT)
                        ? Math.min((getWidth() - 12.0) / Source.WIDTH, (double) h / Source.HEIGHT) : Math.max((getWidth() - 12.0) / Source.WIDTH, (double) h / Source.HEIGHT);
                int w = (int) (Source.WIDTH * scale);
                int ph = (int) (Source.HEIGHT * scale);
                g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g2.drawImage(source.picture(), (getWidth() - w) / 2, 6 + (h - ph) / 2, w, ph, null);
            } else {
                g2.setColor(java.awt.Color.LIGHT_GRAY);
                g2.setFont(Look.small(this));
                String text = "Starts when you go live";
                g2.drawString(text, (getWidth() - g2.getFontMetrics().stringWidth(text)) / 2, 6 + h / 2);
            }
            g2.setClip(all);
            g2.setColor(Look.text());
            Font f = getFont();
            g2.setFont(f);
            String title = source.title();
            int room = getWidth() - 20;
            if (g2.getFontMetrics().stringWidth(title) > room) {
                while (!title.isEmpty() && g2.getFontMetrics().stringWidth(title + "...") > room) {
                    title = title.substring(0, title.length() - 1);
                }
                title += "...";
            }
            g2.drawString(title, 10, getHeight() - 11);
            if (isSelected()) {
                Look.ring(g2, this, Look.highlight(), 2.4, Look.ROUND);
            } else {
                Look.ring(g2, this, Look.line(), 1, Look.ROUND);
            }
            g2.dispose();
        }
    }
}
