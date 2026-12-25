package com.github.ozanaaslan.ts3jbridge.video;

import com.github.ozanaaslan.ts3jbridge.direct.Circle;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Passes on what the user watches, and gets videos from others who pass them on. A message names the person whose
 * video it is, then comes a piece of {@link Fan}.
 */
final class Relay {

    private static final int MOST = 4; // people the user sends to

    interface Got {
        void piece(Person from, Person relay, byte[] piece);

        void lost(Person from);
    }

    private static final class Passing {
        final Set<Person> to = ConcurrentHashMap.newKeySet();
        Fan fan;
    }

    private final Supplier<Circle> open;
    private final Got got;
    private final Map<Person, Passing> passing = new ConcurrentHashMap<>();
    private final Map<Person, Person> sources = new ConcurrentHashMap<>(); // whose video from whom
    private final Set<Person> arrived = ConcurrentHashMap.newKeySet();
    private final Map<Person, byte[]> heads = new ConcurrentHashMap<>(); // the beginning of the sound comes only once
    private Circle circle;
    private boolean on;

    /** @param open the circle for passing on in the current channel */
    Relay(Supplier<Circle> open, Got got) {
        this.open = open;
        this.got = got;
    }

    private static byte[] head(Person from) {
        byte[] name = (from.id() + "\t" + from.uid()).getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(2 + name.length).putShort((short) name.length).put(name).array();
    }

    /** Whether the user helps. */
    synchronized void help(boolean help) {
        on = help;
        if (!help) {
            passing.clear();
            tidy();
        }
    }

    synchronized void passOn(Person from, Person to, boolean yes, int kilobits) {
        if (!yes) {
            Passing p = passing.get(from);
            if (p != null && p.to.remove(to)) {
                p.fan.remove(to);
                if (p.to.isEmpty()) {
                    passing.remove(from);
                }
                tidy();
            }
            return;
        }
        if (!on || from.equals(to) || passing.values().stream().mapToInt(p -> p.to.size()).sum() >= MOST) {
            return;
        }
        Passing p = passing.computeIfAbsent(from, f -> new Passing());
        if (p.fan == null) {
            byte[] head = head(from);
            p.fan = new Fan(new Fan.Line() {
                @Override
                public void send(Person who, byte[] piece) {
                    Circle c = circle;
                    if (c != null) {
                        byte[] m = Arrays.copyOf(head, head.length + piece.length);
                        System.arraycopy(piece, 0, m, head.length, piece.length);
                        c.send(who, m);
                    }
                }

                @Override
                public long waiting(Person who) {
                    Circle c = circle;
                    return c == null ? 0 : c.waiting(who);
                }
            });
            p.fan.rate(kilobits);
            byte[] sound = heads.get(from);
            if (sound != null) {
                p.fan.put(sound);
            }
        }
        p.to.add(to);
        Circle c = circle();
        if (c.people().contains(to)) {
            p.fan.add(to, true);
        }
        c.offer(); // only those who shall get something see it
    }

    /** Something the user watches arrived. */
    void piece(Person from, byte[] piece) {
        if (Fan.kind(piece) == 'H') {
            heads.put(from, piece);
        }
        Passing p = passing.get(from);
        if (p != null) {
            p.fan.put(piece);
        }
    }

    /** Nothing arrives at the moment. */
    void still() {
        passing.values().forEach(p -> p.fan.still());
    }

    /** @param relay null: from the person directly */
    synchronized void takeFrom(Person from, Person relay) {
        arrived.remove(from);
        if (relay == null) {
            if (sources.remove(from) != null) {
                tidy();
            }
        } else {
            sources.put(from, relay);
            circle();
        }
    }

    /** The user does not watch this any more. */
    synchronized void ended(Person from) {
        heads.remove(from);
        passing.remove(from);
        takeFrom(from, null);
        tidy();
    }

    int helped() {
        return passing.values().stream().mapToInt(p -> p.to.size()).sum();
    }

    private Circle circle() {
        if (circle == null) {
            accepted(open.get());
        }
        return circle;
    }

    /** The user trusts somebody who passes something on. */
    synchronized void accepted(Circle c) {
        if (circle == c) {
            return;
        }
        if (circle != null) {
            circle.close();
        }
        circle = c;
        c.hideFrom(p -> passing.values().stream().noneMatch(v -> v.to.contains(p)));
        c.onData(this::received).onJoin(who -> passing.values().stream().filter(p -> p.to.contains(who)).forEach(p -> p.fan.add(who, true))).onChange(() -> {
            if (circle != c) {
                return;
            }
            for (Map.Entry<Person, Person> s : sources.entrySet()) {
                if (arrived.contains(s.getKey()) && !c.people().contains(s.getValue())) {
                    arrived.remove(s.getKey());
                    got.lost(s.getKey());
                }
            }
        });
    }

    private void received(Person relay, byte[] m) {
        if (m.length < 2) {
            return;
        }
        int name = ByteBuffer.wrap(m).getShort();
        if (name < 3 || name > 500 || m.length < 2 + name + Fan.HEAD) {
            return;
        }
        String[] p = new String(m, 2, name, StandardCharsets.UTF_8).split("\t", 2);
        if (p.length != 2 || !p[0].matches("\\d{1,9}")) {
            return;
        }
        Person from = new Person(relay.server(), Integer.parseInt(p[0]), p[1], "");
        if (relay.equals(sources.get(from))) { // nobody else can put something into it
            arrived.add(from);
            got.piece(from, relay, Arrays.copyOfRange(m, 2 + name, m.length));
        }
    }

    private void tidy() {
        if (circle != null && passing.isEmpty()) {
            if (circle.isOffering()) {
                circle.withdraw();
            }
            if (sources.isEmpty()) {
                Circle c = circle;
                circle = null;
                c.close();
            }
        }
    }

    synchronized void close() {
        passing.clear();
        sources.clear();
        arrived.clear();
        heads.clear();
        tidy();
    }
}
