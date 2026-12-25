package com.github.ozanaaslan.ts3jbridge.direct;

import com.github.ozanaaslan.ts3jbridge.api.client.Contacts;
import com.github.ozanaaslan.ts3jbridge.api.store.Store;
import com.github.ozanaaslan.ts3jbridge.api.ui.Look;
import com.github.ozanaaslan.ts3jbridge.api.ui.Panel;
import com.github.ozanaaslan.ts3jbridge.api.ui.Ui;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.EventQueue;
import java.awt.FlowLayout;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.function.Consumer;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;

/** Asks the user whom to trust, one question at a time, and remembers "always". */
final class Questions implements Circles.User {

    private static final String TRUSTED = "trusted.";
    private static final String FRIENDS = "friends";

    private record Question(Person who, String what, String text, String yes, String always, Consumer<Boolean> answer, Runnable remember) {}

    private final Ui ui;
    private final Store store;
    private final Contacts contacts;
    private final Deque<Question> open = new ArrayDeque<>(); // Swing thread; the first one is shown
    private Panel window;
    private Panel list;

    Questions(Ui ui, Store store, Contacts contacts) {
        this.contacts = contacts;
        this.ui = ui;
        this.store = store;
    }

    private static String key(Person who) {
        return TRUSTED + HexFormat.of().formatHex(who.uid().getBytes(StandardCharsets.UTF_8));
    }

    /** Names can be long or full of odd signs. */
    static String name(String name) {
        String clean = name.replaceAll("[\\p{Cntrl}\\p{Cf}]", "").strip();
        return clean.length() > 30 ? clean.substring(0, 30) + "..." : clean;
    }

    static String trustText(String name, String what) {
        return name + " wants to share " + what + " with you.\n\nThis connects your computers directly, so " + name
                + " could see your IP address. Do you trust " + name + "?";
    }

    @Override
    public void trust(Person who, String what, Consumer<Boolean> answer) {
        String name = name(who.name());
        add(new Question(who, what, trustText(name, what), "Yes", "Always", answer, () -> store.set(key(who), name)));
    }

    @Override
    public void share(String what, Consumer<Boolean> answer) {
        if (store.get("share", false)) {
            answer.accept(true);
            return;
        }
        add(new Question(null, what, "Share " + what + " with the people in this channel?\n\nWhoever accepts is connected directly with your computer "
                + "and could see your IP address. This includes people who join the channel later.", "Share", "Always share", answer,
                () -> store.set("share", true)));
    }

    @Override
    public void forget(Person who, String what) {
        EventQueue.invokeLater(() -> {
            Question first = open.peek();
            open.removeIf(q -> who.equals(q.who) && what.equals(q.what));
            if (open.peek() != first) {
                next();
            }
        });
    }

    @Override
    public boolean trusts(Person who) {
        return !store.get(key(who), "").isEmpty() || store.get(FRIENDS, true) && contacts.of(who.clientUid()) == Contacts.Relation.FRIEND;
    }

    void remember(Person who) {
        store.set(key(who), name(who.name()));
    }

    @Override
    public boolean blocks(Person who) {
        return contacts.of(who.clientUid()) == Contacts.Relation.BLOCKED;
    }

    private void add(Question q) {
        EventQueue.invokeLater(() -> {
            open.add(q);
            if (open.size() == 1) {
                next();
            }
        });
    }

    private void next() {
        if (window != null) {
            window.remove();
            window = null;
        }
        Question q = open.peek();
        if (q != null) {
            window = ui.window("Direct connection", 400, 210, () -> view(q.text, q.yes, q.always, yes -> answer(q, yes), q.remember));
            window.onClosed(() -> answer(q, false));
            window.show();
        }
    }

    private void answer(Question q, boolean yes) {
        if (open.peek() == q) {
            open.remove();
            next();
            q.answer.accept(yes);
        }
    }

    static JComponent view(String text, String yes, String always, Consumer<Boolean> answer, Runnable remember) {
        JPanel all = new JPanel(new BorderLayout(0, 12));
        all.setBorder(BorderFactory.createEmptyBorder(16, 16, 14, 16));
        JTextArea words = new JTextArea(text); // not a label: names could contain HTML
        words.setEditable(false);
        words.setFocusable(false);
        words.setLineWrap(true);
        words.setWrapStyleWord(true);
        words.setOpaque(false);
        words.setFont(new JLabel().getFont());
        words.setForeground(Look.text());
        all.add(words, BorderLayout.CENTER);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        Look.Flat no = new Look.Flat(yes.equals("Yes") ? "No" : "Cancel", false, () -> answer.accept(false));
        Look.Flat every = new Look.Flat(always, false, () -> {
            remember.run();
            answer.accept(true);
        });
        Look.Flat ok = new Look.Flat(yes, true, () -> answer.accept(true));
        buttons.add(no);
        buttons.add(every);
        buttons.add(ok);
        all.add(buttons, BorderLayout.SOUTH);
        return all;
    }

    // ---- taking it back

    void showTrusted() {
        EventQueue.invokeLater(() -> {
            if (list != null) {
                list.remove();
            }
            list = ui.window("Trusted people", 360, 320, this::trusted);
            list.show();
        });
    }

    JComponent trusted() {
        JPanel rows = new JPanel();
        rows.setLayout(new BoxLayout(rows, BoxLayout.Y_AXIS));
        rows.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
        JCheckBox share = new JCheckBox("Ask before I share something", !store.get("share", false));
        share.setAlignmentX(0);
        share.addActionListener(e -> store.set("share", !share.isSelected()));
        rows.add(share);
        JCheckBox friends = new JCheckBox("Trust my TeamSpeak friends without asking", store.get(FRIENDS, true));
        friends.setToolTipText("They can then see your IP address when they share something. Blocked people are always kept out.");
        friends.setAlignmentX(0);
        friends.addActionListener(e -> store.set(FRIENDS, friends.isSelected()));
        rows.add(friends);
        rows.add(Box.createVerticalStrut(10));
        boolean any = false;
        for (String key : store.keys().stream().filter(k -> k.startsWith(TRUSTED)).sorted().toList()) {
            any = true;
            JPanel row = new JPanel(new BorderLayout(8, 0));
            row.setAlignmentX(0);
            row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 34));
            JLabel name = new JLabel();
            name.putClientProperty("html.disable", true);
            name.setText(store.get(key, "?"));
            row.add(name, BorderLayout.CENTER);
            Look.Flat remove = new Look.Flat("Remove", false, () -> {
                store.remove(key);
                rows.remove(row);
                rows.revalidate();
                rows.repaint();
            });
            row.add(remove, BorderLayout.EAST);
            rows.add(row);
        }
        if (!any) {
            JLabel none = new JLabel("<html>Nobody yet.<br>People you always accept are listed here.</html>");
            none.setForeground(Look.quiet());
            rows.add(none);
        }
        return new JScrollPane(rows);
    }
}
