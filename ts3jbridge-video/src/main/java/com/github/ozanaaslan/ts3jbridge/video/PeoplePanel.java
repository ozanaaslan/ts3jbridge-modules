package com.github.ozanaaslan.ts3jbridge.video;

import java.awt.BorderLayout;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;

/** Who may watch. Swing thread only. */
final class PeoplePanel extends JPanel {

    private static final long serialVersionUID = 1L;

    /** @param note such as "friend"; @param fixed the tick cannot be changed here */
    record Row(String uid, String name, String note, boolean may, boolean fixed) {}

    private final JPanel rows = new JPanel();
    private final Look.Toggle friends = new Look.Toggle("Only my TeamSpeak friends", false);
    private final transient BiConsumer<String, Boolean> let;
    private transient List<Row> shown;

    PeoplePanel(Runnable back, Consumer<Boolean> onlyFriends, BiConsumer<String, Boolean> let) {
        super(new BorderLayout(0, 12));
        this.let = let;
        JPanel top = new JPanel(new BorderLayout());
        JLabel title = new JLabel("Who can watch");
        title.setFont(Look.bold(title).deriveFont(title.getFont().getSize2D() + 3));
        top.add(title, BorderLayout.WEST);
        top.add(new Look.Flat("Back", false, back), BorderLayout.EAST);
        add(top, BorderLayout.NORTH);
        rows.setLayout(new BoxLayout(rows, BoxLayout.Y_AXIS));
        JPanel hold = new JPanel(new BorderLayout());
        hold.add(rows, BorderLayout.NORTH);
        JScrollPane scroll = new JScrollPane(hold, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(null);
        Look.slimScrollBar(scroll.getVerticalScrollBar());
        JPanel middle = new JPanel(new BorderLayout(0, 10));
        friends.addActionListener(e -> onlyFriends.accept(friends.isSelected()));
        Look.Card only = new Look.Card(new BorderLayout());
        only.setBorder(BorderFactory.createEmptyBorder(9, 14, 9, 14));
        only.add(friends, BorderLayout.CENTER);
        middle.add(only, BorderLayout.NORTH);
        middle.add(scroll, BorderLayout.CENTER);
        add(middle, BorderLayout.CENTER);
        JLabel note = new JLabel("People you blocked in TeamSpeak never see your video.");
        note.setForeground(Look.quiet());
        note.setFont(Look.small(note));
        add(note, BorderLayout.SOUTH);
        show(false, List.of());
    }

    void show(boolean onlyFriends, List<Row> people) {
        friends.setSelected(onlyFriends);
        if (people.equals(shown)) {
            return;
        }
        shown = people;
        rows.removeAll();
        for (Row r : people) {
            Look.Toggle box = new Look.Toggle("", r.may);
            box.setEnabled(!r.fixed);
            box.getAccessibleContext().setAccessibleName(r.name);
            box.addActionListener(e -> let.accept(r.uid, box.isSelected()));
            JLabel name = new JLabel();
            name.putClientProperty("html.disable", true);
            name.setText(r.name);
            JPanel text = new JPanel(new java.awt.GridLayout(0, 1));
            text.setOpaque(false);
            text.add(name);
            if (!r.note.isEmpty()) {
                JLabel note = new JLabel(r.note);
                note.setForeground(Look.quiet());
                note.setFont(Look.small(note));
                text.add(note);
            }
            Look.Card card = new Look.Card(new BorderLayout(10, 0));
            card.setBorder(BorderFactory.createEmptyBorder(6, 12, 6, 12));
            card.add(new Look.Face(r.name), BorderLayout.WEST);
            card.add(text, BorderLayout.CENTER);
            card.add(box, BorderLayout.EAST);
            card.setAlignmentX(0);
            card.setPreferredSize(new java.awt.Dimension(100, 46));
            card.setMaximumSize(new java.awt.Dimension(Integer.MAX_VALUE, 46));
            rows.add(card);
            rows.add(Box.createVerticalStrut(6));
        }
        if (people.isEmpty()) {
            JLabel none = new JLabel("Nobody else is in your channel.");
            none.setForeground(Look.quiet());
            rows.add(none);
        }
        rows.revalidate();
        rows.repaint();
    }
}
