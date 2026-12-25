package com.github.ozanaaslan.ts3jbridge.video;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Follows the connections: less when pictures pile up, more again after a while without trouble. One second is one call. */
final class Automatic {

    private record Step(int height, int rate, int kilobits) {}

    private static final List<Step> STEPS = List.of(new Step(360, 15, 500), new Step(480, 24, 1000), new Step(720, 30, 2000), new Step(720, 30, 3000),
            new Step(1080, 30, 5000), new Step(1080, 60, 8000));
    private static final int BEGIN = 3;
    private static final int SETTLE = 6; // seconds until a step shows an effect
    private static final int PATIENCE = 12;
    private static final int LONGEST = 300;

    private final Quality base;
    private final int last;
    private final Map<Object, Long> left = new HashMap<>();
    private int step = BEGIN;
    private int since;
    private int bad;
    private int good;
    private int patience = PATIENCE;
    private boolean wentUp;

    Automatic(Quality base) {
        this(base, Integer.MAX_VALUE);
    }

    /** @param most kbit/s of the video and the sound */
    Automatic(Quality base, int most) {
        this.base = base;
        int n = STEPS.size() - 1;
        while (n > 0 && STEPS.get(n).kilobits + base.audio() > most) {
            n--;
        }
        last = n;
        step = Math.min(step, last);
    }

    /** The size that is announced; everything smaller is made larger by the viewers. */
    static Quality largest(Quality base) {
        return with(base, STEPS.get(STEPS.size() - 1));
    }

    private static Quality with(Quality q, Step s) {
        return new Quality(s.height, s.rate, s.kilobits, q.encoder(), q.audio(), q.text(), q.compression(), true, q.second());
    }

    Quality now() {
        return with(base, STEPS.get(step));
    }

    /** Whether there is something less. */
    boolean canLess() {
        return step > 0;
    }

    boolean look(List<Fan.Flow> flows) {
        return look(flows, false);
    }

    /**
     * @param apart whether single slow people get the smaller picture anyway; the flows are those of the others
     * @return whether {@link #now} is something else now
     */
    boolean look(List<Fan.Flow> flows, boolean apart) {
        since++;
        double second = now().needs(true) * 1000 / 8.0;
        int slow = 0;
        boolean calm = true;
        for (Fan.Flow f : flows) {
            Long before = left.put(f.who(), f.left());
            boolean lost = before != null && f.left() > before;
            if (lost || f.waiting() > second / 2) {
                slow++;
            }
            calm &= !lost && f.waiting() < second / 8;
        }
        left.keySet().removeIf(who -> flows.stream().noneMatch(f -> f.who().equals(who)));
        // One person with a bad connection gets fewer pictures; the others should not suffer from it.
        bad = slow > 0 && (apart ? slow == flows.size() : 2 * slow >= flows.size()) ? bad + 1 : 0;
        good = calm && !flows.isEmpty() ? good + 1 : 0;
        if (bad >= 2 && since > SETTLE && step > 0) {
            if (wentUp && since < 3 * PATIENCE) {
                patience = Math.min(LONGEST, 2 * patience); // that was too much, do not try it again soon
            }
            wentUp = false;
            return go(step - 1);
        }
        if (good >= patience && since > SETTLE && step < last) {
            wentUp = true;
            return go(step + 1);
        }
        return false;
    }

    /** The next one could not be made. */
    void back() {
        step = Math.max(0, wentUp ? step - 1 : Math.min(last, step + 1));
        patience = LONGEST;
        since = 0;
        good = 0;
    }

    private boolean go(int to) {
        step = to;
        since = 0;
        bad = 0;
        good = 0;
        return true;
    }
}
