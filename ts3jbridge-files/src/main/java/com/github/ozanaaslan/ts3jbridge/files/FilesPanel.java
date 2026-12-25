package com.github.ozanaaslan.ts3jbridge.files;

import com.github.ozanaaslan.ts3jbridge.api.client.Client;
import com.github.ozanaaslan.ts3jbridge.api.ui.Look;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.EventQueue;
import java.awt.FlowLayout;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.datatransfer.DataFlavor;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.ScrollPaneConstants;
import javax.swing.Scrollable;
import javax.swing.TransferHandler;

/** The window with all files on their way, newest first. */
final class FilesPanel extends JPanel {

    private static final long serialVersionUID = 1L;

    interface Actions {
        record Receiver(Client client, String name) {}

        List<Transfer> list();

        Path folder();

        List<Receiver> receivers();

        void send(Receiver to, List<Path> files);

        void clear();

        void reveal(Path file);
    }

    private final transient Actions actions;
    private final JPanel rows = new Rows();
    private final Look.Flat send = new Look.Flat("Send files...", true, this::chooseReceiver);
    private final Look.Flat clear;
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private transient List<Transfer> shown = List.of();

    FilesPanel(Actions actions) {
        super(new BorderLayout());
        this.actions = actions;
        this.clear = new Look.Flat("Clear finished", false, actions::clear);
        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        top.setBorder(BorderFactory.createEmptyBorder(12, 4, 10, 12));
        top.add(send);
        top.add(clear);
        add(top, BorderLayout.NORTH);
        rows.setLayout(new BoxLayout(rows, BoxLayout.Y_AXIS));
        rows.setBorder(BorderFactory.createEmptyBorder(0, 12, 12, 6));
        JScrollPane scroll = new JScrollPane(rows, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(null);
        scroll.getVerticalScrollBar().setUnitIncrement(16);
        Look.slimScrollBar(scroll.getVerticalScrollBar());
        add(scroll, BorderLayout.CENTER);
        setTransferHandler(new TransferHandler() {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean canImport(TransferSupport support) {
                return support.isDrop() && support.isDataFlavorSupported(DataFlavor.javaFileListFlavor);
            }

            @Override
            @SuppressWarnings("unchecked")
            public boolean importData(TransferSupport support) {
                try {
                    List<Path> files = ((List<File>) support.getTransferable().getTransferData(DataFlavor.javaFileListFlavor)).stream().map(File::toPath).toList();
                    whom(FilesPanel.this, to -> actions.send(to, files));
                    return true;
                } catch (Exception e) {
                    return false;
                }
            }
        });
        update();
    }

    /** As wide as the window, so that long names are cut instead of moving the buttons out of sight. */
    private static final class Rows extends JPanel implements Scrollable {
        private static final long serialVersionUID = 1L;

        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        @Override
        public int getScrollableUnitIncrement(java.awt.Rectangle r, int o, int d) {
            return 16;
        }

        @Override
        public int getScrollableBlockIncrement(java.awt.Rectangle r, int o, int d) {
            return r.height;
        }

        @Override
        public boolean getScrollableTracksViewportWidth() {
            return true;
        }

        @Override
        public boolean getScrollableTracksViewportHeight() {
            return false;
        }
    }

    private void chooseReceiver() {
        whom(send, this::choose);
    }

    private void whom(Component at, java.util.function.Consumer<Actions.Receiver> then) {
        JPopupMenu menu = new JPopupMenu();
        List<Actions.Receiver> people = actions.receivers();
        if (people.isEmpty()) {
            menu.add(plain("Nobody else is in your channel")).setEnabled(false);
        }
        people.forEach(p -> {
            javax.swing.JMenuItem item = plain(shorten(p.name(), 40));
            item.addActionListener(e -> then.accept(p));
            menu.add(item);
        });
        menu.show(at, at == send ? 0 : at.getWidth() / 3, at == send ? at.getHeight() : at.getHeight() / 3);
    }

    private static javax.swing.JMenuItem plain(String text) {
        javax.swing.JMenuItem item = new javax.swing.JMenuItem();
        item.putClientProperty("html.disable", Boolean.TRUE);
        item.setText(text);
        return item;
    }

    void choose(Actions.Receiver to) {
        JFileChooser chooser = new JFileChooser();
        chooser.setMultiSelectionEnabled(true);
        chooser.setDialogTitle("Send files to " + shorten(to.name(), 40));
        chooser.setApproveButtonText("Send");
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            actions.send(to, Arrays.stream(chooser.getSelectedFiles()).map(File::toPath).toList());
        }
    }

    /** From any thread; many calls in a row become one. */
    void refresh() {
        if (refreshing.compareAndSet(false, true)) {
            EventQueue.invokeLater(() -> {
                refreshing.set(false);
                update();
            });
        }
    }

    private void update() {
        List<Transfer> now = actions.list().reversed();
        clear.setVisible(now.stream().anyMatch(t -> t.state().isOver()));
        if (!now.equals(shown) || rows.getComponentCount() == 0) {
            shown = now;
            rows.removeAll();
            if (now.isEmpty()) {
                JLabel none = new JLabel("<html>Drop files here, or right-click a person and choose Send files.<br><br>Files go straight from computer to computer."
                        + " The other person has to accept first and could then see your IP address.</html>");
                none.setForeground(Look.quiet());
                rows.add(none);
            }
            for (Transfer t : now) {
                rows.add(new Row(t));
                rows.add(Box.createVerticalStrut(8));
            }
            rows.revalidate();
        }
        for (Component c : rows.getComponents()) {
            if (c instanceof Row r) {
                r.update();
            }
        }
        rows.repaint();
    }

    static String shorten(String text, int most) {
        String clean = text.replaceAll("[\\p{Cntrl}\\p{Cf}]", "").strip();
        if (clean.length() <= most) {
            return clean;
        }
        int end = most / 3; // the end of a file name says what it is
        return clean.substring(0, most - end - 3) + "..." + clean.substring(clean.length() - end);
    }

    /** The line below the bar. */
    static String status(Transfer t) {
        String size = Names.size(t.size());
        return switch (t.state()) {
            case OFFERED -> !t.problem().isEmpty() ? t.problem() : t.isSending() ? size + ", waiting until it is accepted" : size;
            case RUNNING -> {
                double rate = t.rate();
                yield Names.size(t.done()) + " of " + size + (rate < 1 ? "" : ", " + Names.size((long) rate) + "/s, " + Names.time((t.size() - t.done()) / rate) + " left");
            }
            case WAITING, PAUSED -> Names.size(t.done()) + " of " + size + (t.problem().isEmpty() ? "" : ". " + t.problem());
            case DONE -> size + (t.isSending() ? ", sent" : ", received");
            case DECLINED -> t.isSending() ? t.problem() : "Declined";
            case CANCELLED -> t.problem().isEmpty() ? "Cancelled" : t.problem();
            case FAILED -> t.problem();
        };
    }

    private static JLabel label() {
        JLabel l = new JLabel(" ");
        l.putClientProperty("html.disable", Boolean.TRUE);
        l.setMinimumSize(new Dimension(0, l.getPreferredSize().height));
        return l;
    }

    private final class Row extends JPanel {
        private static final long serialVersionUID = 1L;
        private final transient Transfer t;
        private final JLabel who = label();
        private final JLabel name = label();
        private final JLabel status = label();
        private final JLabel warning = label();
        private final JComponent bar = new Bar();
        private final JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        private String mode = "";

        Row(Transfer t) {
            this.t = t;
            setOpaque(false);
            setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
            setAlignmentX(0);
            setBorder(BorderFactory.createEmptyBorder(10, 12, 10, 12));
            who.setFont(Look.small(who));
            who.setForeground(Look.quiet());
            name.setFont(Look.bold(name));
            name.setText(t.name());
            name.setToolTipText(null);
            status.setFont(Look.small(status));
            status.setForeground(Look.quiet());
            warning.setFont(Look.small(warning));
            buttons.setOpaque(false);
            buttons.setBorder(BorderFactory.createEmptyBorder(8, -6, 0, 0));
            for (JComponent c : List.of(who, name, bar, status, warning, buttons)) {
                c.setAlignmentX(0);
                add(c);
            }
        }

        @Override
        public Dimension getMaximumSize() {
            return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
        }

        void update() {
            String person = shorten(t.person().name(), 40);
            boolean asks = !t.isSending() && t.state() == Transfer.State.OFFERED;
            who.setText(asks ? person + " wants to send you a file" : (t.isSending() ? "To " : "From ") + person);
            status.setText(status(t));
            warning.setVisible(asks);
            if (asks) {
                warning.setText(Names.isProgram(t.name()) ? "This is a program: only accept it if you trust " + person + ", who could also see your IP address."
                        : "Accepting connects you directly: " + person + " could see your IP address.");
                warning.setForeground(Names.isProgram(t.name()) ? Look.dark() ? new Color(0xF0A070) : new Color(0xA04000) : Look.quiet());
            }
            bar.setVisible(t.state() != Transfer.State.OFFERED && !(t.state().isOver() && t.state() != Transfer.State.DONE));
            String now = t.state() + (t.isPausedHere() ? "p" : "");
            if (!now.equals(mode)) {
                mode = now;
                buttons.removeAll();
                List<Look.Flat> all = new ArrayList<>();
                switch (t.state()) {
                    case OFFERED -> {
                        if (asks) {
                            all.add(new Look.Flat("Accept", true, () -> t.accept(actions.folder())));
                            all.add(new Look.Flat("Save as...", false, this::saveAs));
                            all.add(new Look.Flat("Decline", false, t::decline));
                        } else {
                            all.add(new Look.Flat("Cancel", false, t::cancel));
                        }
                    }
                    case WAITING, RUNNING, PAUSED -> {
                        all.add(t.isPausedHere() ? new Look.Flat("Resume", true, t::resume) : new Look.Flat("Pause", false, t::pause));
                        all.add(new Look.Flat("Cancel", false, t::cancel));
                    }
                    case DONE -> {
                        if (!t.isSending()) {
                            all.add(new Look.Flat("Show in folder", false, () -> actions.reveal(t.file())));
                        }
                    }
                    default -> { }
                }
                all.forEach(buttons::add);
                buttons.setVisible(!all.isEmpty());
                revalidate();
            }
        }

        private void saveAs() {
            JFileChooser chooser = new JFileChooser(actions.folder().toFile());
            chooser.setSelectedFile(actions.folder().resolve(t.name()).toFile());
            if (chooser.showSaveDialog(FilesPanel.this) == JFileChooser.APPROVE_OPTION) {
                t.acceptAs(chooser.getSelectedFile().toPath());
            }
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = Look.smooth(g);
            g2.setColor(Look.card());
            g2.fill(Look.round(0.5, 0.5, getWidth() - 1, getHeight() - 1, Look.CORNER));
            Look.ring(g2, this, Look.line(), 1, Look.CORNER);
            g2.dispose();
        }

        private final class Bar extends JComponent {
            private static final long serialVersionUID = 1L;

            @Override
            public Dimension getPreferredSize() {
                return new Dimension(100, 18);
            }

            @Override
            public Dimension getMaximumSize() {
                return new Dimension(Integer.MAX_VALUE, 18);
            }

            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = Look.smooth(g);
                double part = t.state() == Transfer.State.DONE ? 1 : t.size() == 0 ? 0 : (double) t.done() / t.size();
                g2.setColor(Look.line());
                g2.fill(Look.round(0, 6, getWidth(), 6, 6));
                if (part > 0) {
                    g2.setColor(t.state() == Transfer.State.RUNNING || t.state() == Transfer.State.DONE ? Look.highlight() : Look.quiet());
                    g2.fill(Look.round(0, 6, Math.max(6, getWidth() * part), 6, 6));
                }
                g2.dispose();
            }
        }
    }
}
