package com.github.ozanaaslan.ts3jbridge.video;

import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Who gets the video from whom, so that the user does not have to send it once for every viewer. Some viewers pass it
 * on to at most two others each; nobody is more than one step away.
 */
final class Tree {

    static final int CHILDREN = 2;
    private static final double PATIENCE = 90; // seconds; people may have to answer a question first
    private static final double REST = 600; // before two people are asked again

    interface Orders {
        void passOn(Person relay, Person child);

        void passOnNoMore(Person relay, Person child);

        /** They still get it from the user until it arrives from the relay. */
        void takeFrom(Person child, Person relay);
    }

    private record Pair(Person child, Person relay) {}

    private record Trial(Person relay, double since) {}

    private final Orders orders;
    private final Map<Person, Person> via = new HashMap<>();
    private final Map<Person, Trial> trials = new HashMap<>();
    private final Map<Pair, Double> refused = new HashMap<>();
    private final Set<Person> bad = new java.util.HashSet<>();

    Tree(Orders orders) {
        this.orders = orders;
    }

    synchronized void clear() {
        via.forEach((child, relay) -> orders.passOnNoMore(relay, child));
        trials.forEach((child, t) -> orders.passOnNoMore(t.relay, child));
        via.clear();
        trials.clear();
        refused.clear();
        bad.clear();
    }

    synchronized Collection<Person> children() {
        return List.copyOf(via.keySet());
    }

    synchronized boolean isEmpty() {
        return via.isEmpty() && trials.isEmpty();
    }

    private long load(Person relay) {
        return via.values().stream().filter(relay::equals).count() + trials.values().stream().filter(t -> t.relay.equals(relay)).count();
    }

    /**
     * Once a second.
     *
     * @param direct people who get it from the user
     * @param most   so many should be left of them
     * @param able   whether somebody agreed to pass it on, and can keep up
     * @param modern whether somebody can get it from others
     */
    synchronized void plan(List<Person> direct, int most, Predicate<Person> able, Predicate<Person> modern, double now) {
        trials.entrySet().removeIf(t -> {
            if (now - t.getValue().since < PATIENCE) {
                return false;
            }
            refused.put(new Pair(t.getKey(), t.getValue().relay), now);
            orders.passOnNoMore(t.getValue().relay, t.getKey());
            return true;
        });
        refused.values().removeIf(at -> now - at > REST);
        long over = direct.stream().filter(p -> !trials.containsKey(p)).count() - most;
        for (int i = direct.size() - 1; i >= 0 && over > 0; i--) {
            Person child = direct.get(i);
            if (trials.containsKey(child) || load(child) > 0 || !modern.test(child)) {
                continue;
            }
            Person relay = direct.stream().filter(r -> !r.equals(child) && !trials.containsKey(r) && !bad.contains(r) && able.test(r) && load(r) < CHILDREN
                    && !refused.containsKey(new Pair(child, r))).min(java.util.Comparator.comparingLong(this::load)).orElse(null);
            if (relay != null) {
                trials.put(child, new Trial(relay, now));
                orders.passOn(relay, child);
                orders.takeFrom(child, relay);
                over--;
            }
        }
    }

    /** It arrives from the relay. @return whether that was wanted */
    synchronized boolean arrived(Person child) {
        Trial t = trials.remove(child);
        if (t != null) {
            via.put(child, t.relay);
        }
        return t != null;
    }

    /** Somebody wants it from the user again: the relay is too slow, or gone. */
    synchronized void failed(Person child, boolean changedIt, double now) {
        Person relay = release(child);
        if (relay != null) {
            refused.put(new Pair(child, relay), now);
            if (changedIt) {
                bad.add(relay);
            }
        }
    }

    private Person release(Person child) {
        Trial t = trials.remove(child);
        Person relay = t != null ? t.relay : via.remove(child);
        if (relay != null) {
            orders.passOnNoMore(relay, child);
        }
        return relay;
    }

    /** Somebody gets the smaller picture now, which is not for the others. @return who got it from them, and now needs it from the user */
    synchronized List<Person> weak(Person who) {
        via.forEach((child, relay) -> {
            if (relay.equals(who)) {
                orders.passOnNoMore(who, child);
            }
        });
        trials.forEach((child, t) -> {
            if (t.relay.equals(who)) {
                orders.passOnNoMore(who, child);
            }
        });
        return gone(who);
    }

    /** Somebody does not watch any more. @return who got it from them, and now needs it from the user */
    synchronized List<Person> gone(Person who) {
        release(who);
        trials.values().removeIf(t -> t.relay.equals(who));
        List<Person> alone = via.entrySet().stream().filter(e -> e.getValue().equals(who)).map(Map.Entry::getKey).toList();
        alone.forEach(via::remove);
        return alone;
    }
}
