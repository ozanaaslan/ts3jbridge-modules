package com.github.ozanaaslan.ts3jbridge.video;

import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Decides who gets the smaller picture, so that one slow connection changes nothing for the others. One second is one call. */
final class Weak {

    private static final int BAD = 2; // seconds
    private static final int SETTLE = 5;
    private static final int PATIENCE = 20; // before the large one is tried again
    private static final int LONGEST = 300;

    private static final class One {
        long left;
        int bad;
        int good;
        int since = SETTLE;
        int patience = PATIENCE;
        boolean seen;
        boolean cameBack;
    }

    private final Map<Person, One> people = new HashMap<>();

    interface Change {
        void smaller(Person who, boolean on);
    }

    /**
     * @param large    kbit/s of the large picture
     * @param small    kbit/s of the smaller one
     * @param together whether the large one gets less by itself, if it is too much for everybody
     */
    void look(List<Fan.Flow> flows, int large, int small, boolean together, Change change) {
        people.keySet().removeIf(who -> flows.stream().noneMatch(f -> f.who().equals(who)));
        boolean everybody = together && flows.stream().filter(f -> !f.small()).allMatch(f -> isSlow(f, large));
        for (Fan.Flow f : flows) {
            One o = people.computeIfAbsent(f.who(), w -> new One());
            int kilobits = f.small() ? small : large;
            boolean slow = isSlow(f, kilobits);
            boolean calm = !slow && f.waiting() < kilobits * 1000L / 64;
            o.left = f.left();
            o.seen = true;
            o.since++;
            o.bad = slow ? o.bad + 1 : 0;
            o.good = calm ? o.good + 1 : 0;
            if (!f.small() && o.bad >= BAD && o.since > SETTLE && !everybody) {
                if (o.cameBack && o.since < 3 * PATIENCE) {
                    o.patience = Math.min(LONGEST, 2 * o.patience); // that was too much, do not try it again soon
                }
                move(o);
                change.smaller(f.who(), true);
            } else if (f.small() && o.good >= o.patience) {
                move(o);
                o.cameBack = true;
                change.smaller(f.who(), false);
            }
        }
    }

    private static void move(One o) {
        o.since = 0;
        o.bad = 0;
        o.good = 0;
    }

    private boolean isSlow(Fan.Flow f, int kilobits) {
        One o = people.get(f.who());
        return o != null && o.seen && f.left() > o.left || f.waiting() > kilobits * 1000L / 16;
    }
}
