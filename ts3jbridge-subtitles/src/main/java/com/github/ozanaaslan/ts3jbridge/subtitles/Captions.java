package com.github.ozanaaslan.ts3jbridge.subtitles;

import com.github.ozanaaslan.ts3jbridge.api.ui.Bubble;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.function.Function;

/**
 * The texts on screen: one for each person, for as long as it takes to read them.
 *
 * @param <K> who is talking
 */
final class Captions<K> implements Speech.Output<K> {

    /** About two lines; of a longer phrase the end is shown. */
    static final int LONGEST = 130;

    private static final class Caption {
        private final Bubble bubble;
        private long until = Long.MAX_VALUE;

        Caption(Bubble bubble) {
            this.bubble = bubble;
        }
    }

    private final Function<K, Bubble> bubbles;
    private final Map<K, Caption> captions = new HashMap<>();

    Captions(Function<K, Bubble> bubbles) {
        this.bubbles = bubbles;
    }

    @Override
    public synchronized void text(K who, String text, boolean last) {
        if (text.isBlank()) {
            Caption old = last ? captions.remove(who) : null;
            if (old != null) {
                old.bubble.remove();
            }
            return;
        }
        Caption caption = captions.computeIfAbsent(who, w -> new Caption(bubbles.apply(w)));
        String shown = end(text);
        caption.bubble.setText(shown);
        caption.until = last ? System.currentTimeMillis() + Math.max(2500, 60L * shown.length()) : Long.MAX_VALUE;
    }

    /** Takes away what has been there long enough. */
    synchronized void tidy() {
        long now = System.currentTimeMillis();
        for (Iterator<Caption> i = captions.values().iterator(); i.hasNext();) {
            Caption caption = i.next();
            if (now > caption.until) {
                caption.bubble.remove();
                i.remove();
            }
        }
    }

    synchronized void clear() {
        captions.values().forEach(c -> c.bubble.remove());
        captions.clear();
    }

    static String end(String text) {
        if (text.length() <= LONGEST) {
            return text;
        }
        int from = text.indexOf(' ', text.length() - LONGEST);
        return "… " + text.substring(from < 0 ? text.length() - LONGEST : from + 1);
    }
}
