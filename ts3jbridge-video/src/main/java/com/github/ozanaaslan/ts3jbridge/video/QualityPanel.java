package com.github.ozanaaslan.ts3jbridge.video;

import java.awt.BorderLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.util.List;
import java.util.function.Function;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;

/** A preset, or every value by itself. Swing thread only. */
final class QualityPanel extends JPanel {

    private static final long serialVersionUID = 1L;
    private static final String OWN = "Custom";

    private final JComboBox<Object> preset = new Look.Choice<>();
    private final JComboBox<Compression> compression = new Look.Choice<>(Compression.values());
    private final JComboBox<Integer> height = box(Quality.HEIGHTS, h -> h + "p");
    private final JComboBox<Integer> rate = box(Quality.RATES, r -> r + " fps");
    private final JComboBox<Integer> kilobits = box(Quality.KILOBITS, k -> megabits(k) + " Mbit/s");
    private final JComboBox<Integer> audio = box(Quality.AUDIO, a -> a + " kbit/s");
    private final JComboBox<Quality.Encoder> encoder = new Look.Choice<>(Quality.Encoder.values());
    private final Look.Toggle text = new Look.Toggle("Keep small text sharp", false);
    private final Look.Toggle second = new Look.Toggle("Smaller picture for slow connections", false);
    private final JPanel details = new JPanel(new GridBagLayout());
    private final Look.Flat more;
    private final transient Runnable changed;
    private boolean filling;

    QualityPanel(Quality before, Runnable changed) {
        super(new BorderLayout(0, 10));
        setOpaque(false);
        this.changed = changed;
        for (Quality.Preset p : Quality.Preset.values()) {
            preset.addItem(p);
        }
        preset.addItem(OWN);
        more = new Look.Flat("Details", false, () -> open(!details.isVisible()));
        JPanel top = new JPanel(new GridBagLayout());
        top.setOpaque(false);
        details.setOpaque(false);
        GridBagConstraints t = new GridBagConstraints();
        t.fill = GridBagConstraints.HORIZONTAL;
        t.insets = new Insets(0, 0, 0, 8);
        top.add(name("Quality", preset), t);
        t.weightx = 1;
        top.add(preset, t);
        t.weightx = 0;
        t.insets = new Insets(0, 8, 0, 8);
        top.add(name("Compression", compression), t);
        t.weightx = 0.6;
        top.add(compression, t);
        t.weightx = 0;
        t.insets = new Insets(0, 4, 0, 0);
        top.add(more, t);
        add(top, BorderLayout.NORTH);
        row(0, 0, "Resolution", height);
        row(0, 1, "Frame rate", rate);
        row(1, 0, "Video", kilobits);
        row(1, 1, "Sound", audio);
        row(2, 0, "Encoder", encoder);
        GridBagConstraints c = new GridBagConstraints();
        c.gridx = 2;
        c.gridy = 2;
        c.gridwidth = 2;
        c.anchor = GridBagConstraints.WEST;
        c.insets = new Insets(4, 16, 4, 0);
        details.add(text, c);
        c.gridx = 0;
        c.gridy = 3;
        c.gridwidth = 4;
        c.insets = new Insets(4, 0, 0, 0);
        details.add(second, c);
        second.setToolTipText("Whoever cannot keep up gets a second, smaller picture instead of missing some. For everybody else nothing changes.");
        height.setToolTipText("Never larger than the screen or window itself. 1440p needs this version of the module on the other side, too.");
        encoder.setToolTipText("Automatic takes what is less work for this computer");
        text.setToolTipText("Letters stay clearer when the picture is made smaller. Costs a little more work.");
        add(details, BorderLayout.CENTER);
        set(before);
        open(before.preset() == null);
        preset.addActionListener(e -> {
            if (!filling) {
                if (preset.getSelectedItem() instanceof Quality.Preset p) {
                    set(p.quality.with(quality().encoder(), quality().compression()).second(quality().second()));
                } else {
                    open(true);
                }
                changed.run();
            }
        });
        for (JComboBox<?> b : List.of(height, rate, kilobits, audio, encoder, compression)) {
            b.addActionListener(e -> edited());
        }
        text.addActionListener(e -> edited());
        second.addActionListener(e -> edited());
    }

    private void row(int y, int column, String name, JComponent what) {
        GridBagConstraints c = new GridBagConstraints();
        c.gridy = y;
        c.gridx = 2 * column;
        c.anchor = GridBagConstraints.WEST;
        c.fill = GridBagConstraints.HORIZONTAL;
        c.insets = new Insets(4, column == 0 ? 0 : 16, 4, 8);
        details.add(name(name, what), c);
        c.gridx++;
        c.weightx = 1;
        c.insets = new Insets(4, 0, 4, 0);
        details.add(what, c);
    }

    private static JLabel name(String text, JComponent of) {
        JLabel l = new JLabel(text);
        l.setForeground(Look.quiet());
        l.setLabelFor(of);
        return l;
    }

    private static JComboBox<Integer> box(List<Integer> values, Function<Integer, String> name) {
        return new Look.Choice<>(values.toArray(Integer[]::new)).as(name);
    }

    static String megabits(int kilobits) {
        return kilobits % 1000 == 0 ? String.valueOf(kilobits / 1000) : String.format(java.util.Locale.ROOT, "%.1f", kilobits / 1000.0);
    }

    private void open(boolean on) {
        details.setVisible(on);
        more.setText(on ? "Less" : "Details");
        revalidate();
    }

    /** Shows only what this computer can make. */
    void available(java.util.Set<Compression> can) {
        filling = true;
        Object chosen = compression.getSelectedItem();
        compression.removeAllItems();
        for (Compression c : Compression.values()) {
            if (can.contains(c)) {
                compression.addItem(c);
            }
        }
        compression.setSelectedItem(can.contains(chosen) ? chosen : Compression.H264);
        filling = false;
        refreshUse();
        changed.run();
    }

    /** What is chosen by the program, or has no meaning, cannot be changed. */
    private void refreshUse() {
        boolean exact = compression.getSelectedItem() == Compression.LOSSLESS;
        boolean automatic = preset.getSelectedItem() == Quality.Preset.AUTOMATIC && !exact;
        height.setEnabled(!automatic && !exact);
        rate.setEnabled(!automatic);
        kilobits.setEnabled(!automatic && !exact);
        text.setEnabled(!exact);
        second.setEnabled(!exact);
        compression.setToolTipText(compression.getSelectedItem() instanceof Compression c ? c.hint : null);
    }

    private void edited() {
        if (!filling) {
            filling = true;
            Quality.Preset p = quality().preset();
            preset.setSelectedItem(p == null ? OWN : p);
            filling = false;
            refreshUse();
            changed.run();
        }
    }

    Quality quality() {
        return new Quality((Integer) height.getSelectedItem(), (Integer) rate.getSelectedItem(), (Integer) kilobits.getSelectedItem(),
                (Quality.Encoder) encoder.getSelectedItem(), (Integer) audio.getSelectedItem(), text.isSelected(),
                (Compression) compression.getSelectedItem(), preset.getSelectedItem() == Quality.Preset.AUTOMATIC, second.isSelected());
    }

    void set(Quality q) {
        filling = true;
        height.setSelectedItem(q.height());
        rate.setSelectedItem(q.rate());
        kilobits.setSelectedItem(q.kilobits());
        encoder.setSelectedItem(q.encoder());
        audio.setSelectedItem(q.audio());
        text.setSelected(q.text());
        second.setSelected(q.second());
        compression.setSelectedItem(q.compression());
        preset.setSelectedItem(q.preset() == null ? OWN : q.preset());
        filling = false;
        refreshUse();
    }
}
