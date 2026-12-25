package com.github.ozanaaslan.ts3jbridge.video;

import com.github.ozanaaslan.ts3jbridge.direct.Circle;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.awt.geom.Point2D;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/**
 * Who watches whom. The first byte says what a message is:
 * <pre>
 *   I  I share: width, height, 1 with sound, kind, compression if it is not H.264; as text with tabs
 *   J  I still share this, every few seconds: whoever missed I learns it, and if it stops coming, I am gone
 *   N  I stopped            P  a small picture for who does not watch
 *   C  I know pieces, and 1 if I pass videos on
 *   W  I want to watch      U  not any more
 *   S  a piece of the video, see {@link Fan}; V and A for people with an earlier version
 *   R  pass it on to ...    r  not any more       T  try to get it from ...
 *   O  I get it from them   B  they changed it
 *   L  you may point, with this colour, and 64 more if I know the kinds of pointing, and 32 more if the pointers of the
 *      others are in my picture already; empty: you may not
 *   M  I point there, two numbers from 0 to 65535, and what kind, see {@link Pointers.Kind}; empty: not any more
 *   m  somebody points there: who, colour and eight times the kind, place and name; without the last two: not any more
 *   D  numbers from and to, and a digest of these pieces: so whoever passes them on cannot change them
 * </pre>
 */
final class Exchange {

    /** @param kind "SCREEN", "WINDOW" or "CAMERA"; the title of a window stays private */
    record Info(int width, int height, boolean sound, String kind, Compression compression) {
        static Info of(String text) {
            String[] p = text.split("\t");
            if (p.length < 4 || p.length > 5 || !p[0].matches("\\d{2,4}") || !p[1].matches("\\d{2,4}") || !List.of("SCREEN", "WINDOW", "CAMERA").contains(p[3])) {
                return null;
            }
            Compression c = Compression.H264;
            if (p.length == 5) {
                c = Arrays.stream(Compression.values()).filter(v -> v.name().equals(p[4])).findFirst().orElse(null);
            }
            int w = Integer.parseInt(p[0]);
            int h = Integer.parseInt(p[1]);
            return c == null || w < 16 || h < 16 || w * h > 2560 * 1600 ? null : new Info(w, h, p[2].equals("1"), p[3], c);
        }

        @Override
        public String toString() {
            return width + "\t" + height + "\t" + (sound ? 1 : 0) + "\t" + kind + (compression == Compression.H264 ? "" : "\t" + compression.name());
        }
    }

    interface Listener {
        /** Also when somebody goes on with something else. */
        void shares(Person who, Info info);

        void stopped(Person who);

        void preview(Person who, Preview picture);

        /** @param recorded in milliseconds on the clock of the sender, -1 if it is not known */
        void video(Person who, byte[] unit, int recorded);

        void sound(Person who, byte[] pages, int recorded);

        void viewersChanged();

        /** The user shall pass on what this person shares. */
        void passOn(Person from, Person to, boolean on);

        /** The user may get it from this person instead; null: from the one who shares it. */
        void takeFrom(Person from, Person relay);

        /** Whether the user may point on this video, and with which colour; less than 0: no. */
        default void pointing(Person on, int colour) {}

        /** Somebody points. On the video of the user if on is null. @param at null: not any more */
        default void pointer(Person on, int who, String name, int colour, Point2D at, Pointers.Kind kind) {}

        /** A piece arrived, which others may be waiting for. */
        void piece(Person from, byte[] piece);
    }

    /** What the user watches. */
    private static final class Watched {
        long picture; // the last number of each kind
        long sound;
        boolean head;
        Person relay; // null: directly
        final Map<Long, byte[]> digests = new LinkedHashMap<>();
        byte[] claim;
        long claimed;
        int gaps;
    }

    private record Peer(boolean relays) {}

    private static final int POINTS = 40; // a second and person
    private static final int KINDS = 64;
    private static final int SEEN = 32;
    private static final double AGAIN = 5; // seconds between two J
    private static final double GONE = 25; // without any of them

    /** Somebody who may point on the video of the user. */
    private static final class Hand {
        final int colour;
        boolean there;
        double second;
        int count;

        Hand(int colour) {
            this.colour = colour;
        }
    }

    private final Circle circle;
    private final Listener listener;
    private final Predicate<Person> allowed;
    private final Set<Person> told = ConcurrentHashMap.newKeySet(); // they know that the user shares something
    private final Map<Person, Info> sharing = new ConcurrentHashMap<>();
    private final Map<Person, Watched> watching = new ConcurrentHashMap<>();
    private final Map<Person, Peer> peers = new ConcurrentHashMap<>();
    private final List<Person> order = new CopyOnWriteArrayList<>(); // of everybody who watches the user
    private final Fan fan;
    private final Tree tree;
    private Info own;
    private volatile Preview small;
    private long number;
    private int mostDirect = 2;
    private MessageDigest sum;
    private long sumFrom;
    private volatile boolean relays;
    private boolean pointing; // viewers may point
    private final Set<Person> knowKinds = java.util.concurrent.ConcurrentHashMap.newKeySet(); // others have an earlier version
    private final Map<Person, Hand> hands = new HashMap<>();
    private boolean drawn; // the pointers are in the picture of the user
    private final Set<Person> draw = ConcurrentHashMap.newKeySet(); // and in the pictures of these
    private final Map<Person, Double> alive = new ConcurrentHashMap<>(); // when those who say J were last heard
    private double said = now();

    /** @param allowed who may watch the user */
    Exchange(Circle circle, Predicate<Person> allowed, Listener listener) {
        this.allowed = allowed;
        this.circle = circle;
        this.listener = listener;
        fan = new Fan(new Fan.Line() {
            @Override
            public void send(Person to, byte[] message) {
                circle.send(to, message);
            }

            @Override
            public void send(java.util.Collection<Person> to, byte[] message) {
                circle.send(to, message);
            }

            @Override
            public long waiting(Person to) {
                return circle.waiting(to);
            }
        });
        tree = new Tree(new Tree.Orders() {
            @Override
            public void passOn(Person relay, Person child) {
                circle.send(relay, message('R', name(child)));
            }

            @Override
            public void passOnNoMore(Person relay, Person child) {
                circle.send(relay, message('r', name(child)));
            }

            @Override
            public void takeFrom(Person child, Person relay) {
                circle.send(child, message('T', name(relay)));
            }
        });
    }

    private static byte[] name(Person p) {
        return (p.id() + "\t" + p.uid()).getBytes(StandardCharsets.UTF_8);
    }

    private static Person person(Person from, byte[] data) {
        String[] p = new String(data, StandardCharsets.UTF_8).split("\t", 2);
        return data.length > 500 || p.length != 2 || !p[0].matches("\\d{1,9}") ? null : new Person(from.server(), Integer.parseInt(p[0]), p[1], "");
    }

    private static double now() {
        return System.nanoTime() / 1e9;
    }

    // ---- sharing

    synchronized void share(Info info, int kilobits) {
        tree.clear();
        order.clear();
        hands.clear();
        fan.clear();
        fan.rate(kilobits);
        small = null;
        sum = null;
        own = info;
        told.clear();
        said = now(); // they hear I first
        check();
    }

    /** The same video goes on with more or less. */
    void rate(int kilobits) {
        fan.rate(kilobits);
    }

    /** @param kilobits of the smaller picture, 0 if there is none */
    void rateSmall(int kilobits) {
        fan.rateSmall(kilobits);
    }

    /** Whoever gets the smaller picture does not pass it on, and gets it from the user. */
    synchronized void small(Person who, boolean on) {
        if (!order.contains(who) || !fan.has(who)) {
            return;
        }
        fan.small(who, on);
        if (on) {
            for (Person p : tree.weak(who)) {
                if (order.contains(p)) {
                    fan.add(p, true);
                }
            }
        }
        listener.viewersChanged();
    }

    /** Whether somebody waits for a whole picture, to change to it. */
    boolean waitsFor(boolean small) {
        return fan.waitsFor(small);
    }

    /** To how many people the user sends it; the others shall get it from them. */
    synchronized void direct(int most) {
        mostDirect = most;
    }

    /** Once a second. Tells the people who may watch and do not know it yet, and stops for those who may not any more. */
    synchronized void check() {
        for (Map.Entry<Person, Watched> w : watching.entrySet()) {
            verify(w.getKey(), w.getValue());
        }
        double time = now();
        for (Map.Entry<Person, Double> a : List.copyOf(alive.entrySet())) {
            if (time - a.getValue() > GONE) {
                if (watching.containsKey(a.getKey())) {
                    watch(a.getKey(), false); // they may come back, and would go on sending
                }
                ended(a.getKey());
            }
        }
        Info i = own;
        if (i == null) {
            return;
        }
        for (Person p : circle.people()) {
            if (allowed.test(p)) {
                if (told.add(p)) {
                    circle.send(p, message('I', i.toString().getBytes(StandardCharsets.UTF_8)));
                    if (small != null) {
                        circle.send(p, message('P', small.pack()));
                    }
                }
            } else if (told.remove(p)) {
                circle.send(p, message('N', new byte[0]));
                leaves(p);
            }
        }
        if (time - said > AGAIN) {
            said = time;
            circle.send(List.copyOf(told), message('J', i.toString().getBytes(StandardCharsets.UTF_8)));
        }
        Map<Person, Fan.Flow> flows = new HashMap<>();
        fan.flows().forEach(f -> flows.put(f.who(), f));
        tree.plan(order.stream().filter(p -> fan.has(p) && !fan.isSmall(p)).toList(), mostDirect, p -> peers.containsKey(p) && peers.get(p).relays && flows.containsKey(p) && flows.get(p).waiting() < 100_000,
                peers::containsKey, now());
        claim();
    }

    /** Says what the last pieces were, to those who get them from others. */
    private void claim() {
        if (sum != null && number >= sumFrom) {
            byte[] m = message('D', ByteBuffer.allocate(48).putLong(sumFrom).putLong(number).put(sum.digest()).array());
            tree.children().forEach(p -> circle.send(p, m));
        }
        sum = tree.isEmpty() ? null : sha();
        sumFrom = number + 1;
    }

    /** Nothing moves. */
    void still() {
        fan.still();
    }

    void preview(Preview p) {
        if (!isSharing()) {
            return;
        }
        Preview last = small;
        if (last != null && java.util.Arrays.equals(last.points(), p.points())) {
            return; // nothing moves
        }
        small = p;
        byte[] m = message('P', p.pack());
        circle.send(told.stream().filter(who -> !order.contains(who) && circle.waiting(who) < 50_000).toList(), m);
    }

    List<Fan.Flow> flows() {
        return fan.flows();
    }

    synchronized void stop() {
        if (own != null) {
            own = null;
            pointing = false;
            tree.clear();
            order.clear();
            hands.clear();
            fan.clear();
            circle.people().stream().filter(told::remove).forEach(p -> circle.send(p, message('N', new byte[0])));
            told.clear();
        }
    }

    synchronized boolean isSharing() {
        return own != null;
    }

    List<Person> viewers() {
        return List.copyOf(order);
    }

    /** How many of them get it from others. */
    int passedOn() {
        return tree.children().size();
    }

    synchronized void video(byte[] unit, int recorded) {
        if (own != null) {
            put(own.compression.isKey(unit) ? 'K' : 'V', unit, recorded);
        }
    }

    synchronized void smallVideo(byte[] unit, int recorded) {
        if (own != null) {
            fan.putSmall(Fan.piece(number, recorded, own.compression.isKey(unit) ? 'K' : 'V', unit));
        }
    }

    synchronized void sound(byte[] page, int recorded) {
        if (own != null) {
            put('A', page, recorded);
        }
    }

    /** What everybody needs before the first sound. */
    synchronized void soundHead(byte[] head) {
        fan.put(Fan.piece(0, -1, 'H', head));
    }

    private void put(char kind, byte[] data, int recorded) {
        byte[] piece = Fan.piece(++number, recorded, kind, data);
        if (sum != null) {
            sum.update(sha().digest(piece));
        }
        fan.put(piece);
    }

    private void leaves(Person who) {
        boolean was = order.remove(who);
        unpoint(who);
        hands.remove(who);
        fan.remove(who);
        for (Person p : tree.gone(who)) {
            if (order.contains(p)) {
                fan.add(p, true);
            }
        }
        if (was) {
            listener.viewersChanged();
        }
    }

    // ---- pointing

    /** Whether viewers may point on what the user shares. */
    synchronized void pointing(boolean on) {
        if (own != null && pointing != on) {
            pointing = on;
            if (!on) {
                List.copyOf(hands.keySet()).forEach(this::unpoint);
                hands.clear();
            }
            order.forEach(this::mayPoint);
        }
    }

    private void mayPoint(Person who) {
        if (!pointing) {
            circle.send(who, message('L', new byte[0]));
            return;
        }
        int colour = 0;
        while (colour < Pointers.COLOURS - 1 && taken(colour)) {
            colour++;
        }
        Hand h = new Hand(taken(colour) ? hands.size() % Pointers.COLOURS : colour);
        hands.put(who, h);
        circle.send(who, may(h));
    }

    /** Whether the pointers are drawn on the shared screen and recorded with it: then viewers must not draw them once more. */
    synchronized void drawn(boolean on) {
        if (drawn != on) {
            drawn = on;
            hands.forEach((who, h) -> circle.send(who, may(h)));
        }
    }

    private byte[] may(Hand h) {
        return message('L', new byte[] {(byte) (h.colour + KINDS + (drawn ? SEEN : 0))});
    }

    private boolean taken(int colour) {
        return hands.values().stream().anyMatch(h -> h.colour == colour);
    }

    private void unpoint(Person who) {
        Hand h = hands.get(who);
        if (h != null && h.there) {
            h.there = false;
            pointer(who, h, new byte[0], Pointers.Kind.LOOKS);
        }
    }

    /** To everybody else, by the user: so nobody can point who may not, or with the name of somebody else. */
    private void pointer(Person who, Hand h, byte[] at, Pointers.Kind kind) {
        String name = who.name().replaceAll("[\\p{Cntrl}\\p{Cf}]", "");
        byte[] n = at.length == 0 ? at : name.substring(0, Math.min(30, name.length())).getBytes(StandardCharsets.UTF_8);
        byte[] m = message('m', ByteBuffer.allocate(5 + at.length + n.length).putInt(who.id()).put((byte) (h.colour + Pointers.COLOURS * kind.ordinal())).put(at).put(n).array());
        circle.send(order.stream().filter(p -> !p.equals(who) && circle.waiting(p) < 50_000).toList(), m);
        listener.pointer(null, who.id(), name, h.colour, place(at, 0), kind);
    }

    private static Pointers.Kind kind(int number) {
        Pointers.Kind[] all = Pointers.Kind.values();
        return number < 0 || number >= all.length ? Pointers.Kind.POINTS : all[number];
    }

    private static Point2D place(byte[] data, int from) {
        return data.length < from + 4 ? null
                : new Point2D.Double(((data[from] & 0xff) << 8 | data[from + 1] & 0xff) / 65535.0, ((data[from + 2] & 0xff) << 8 | data[from + 3] & 0xff) / 65535.0);
    }

    /** The user points on what this person shares. @param at null: not any more */
    void point(Person on, Point2D at, Pointers.Kind kind) {
        if (!watching.containsKey(on)) {
            return;
        }
        boolean kinds = knowKinds.contains(on);
        if (at == null || !kinds && kind == Pointers.Kind.LOOKS) { // there it would look as if the user pointed
            circle.send(on, message('M', new byte[0]));
            return;
        }
        ByteBuffer b = ByteBuffer.allocate(kinds ? 5 : 4).putShort((short) Math.round(at.getX() * 65535)).putShort((short) Math.round(at.getY() * 65535));
        circle.send(on, message('M', (kinds ? b.put((byte) kind.ordinal()) : b).array()));
    }

    // ---- watching

    Map<Person, Info> sharing() {
        return Map.copyOf(sharing);
    }

    /** Whether the user passes videos on to others. */
    void relays(boolean on) {
        relays = on;
        watching.keySet().forEach(p -> circle.send(p, message('C', on ? "1" : "0")));
    }

    void watch(Person who, boolean on) {
        if (on) {
            watching.put(who, new Watched());
            circle.send(who, message('C', relays ? "1" : "0"));
        } else {
            watching.remove(who);
            listener.takeFrom(who, null);
        }
        circle.send(who, message(on ? 'W' : 'U', new byte[0]));
    }

    /** Where it comes from; null: directly, or not watching. */
    Person relay(Person who) {
        Watched w = watching.get(who);
        return w == null ? null : w.relay;
    }

    /** A piece that somebody else passed on. The caller knows that they should. */
    synchronized void passed(Person from, Person relay, byte[] piece) {
        Watched w = watching.get(from);
        if (w == null || piece.length < Fan.HEAD || piece[0] != 'S') {
            return;
        }
        if (w.relay == null) {
            if (Fan.kind(piece) != 'K' && Fan.kind(piece) != 'V') {
                return; // the sound alone does not mean that it works; until then it still comes directly
            }
            w.relay = relay;
            w.digests.clear();
            w.claim = null;
            w.gaps = 0;
            circle.send(from, message('O', new byte[0]));
        }
        if (Fan.number(piece) != 0) {
            w.digests.put(Fan.number(piece), sha().digest(piece));
            if (w.digests.size() > 5000) {
                w.digests.remove(w.digests.keySet().iterator().next());
            }
        }
        piece(from, w, piece);
    }

    /** The relay is gone. */
    synchronized void relayLost(Person from) {
        directly(from, watching.get(from), false);
    }

    private void directly(Person from, Watched w, boolean changedIt) {
        if (w != null && w.relay != null) {
            w.relay = null;
            w.digests.clear();
            w.claim = null;
            listener.takeFrom(from, null);
            circle.send(from, message(changedIt ? 'B' : 'W', new byte[0]));
        }
    }

    /** Compares what came through somebody else with what the sender says about it. */
    private void verify(Person from, Watched w) {
        if (w.relay == null || w.claim == null) {
            return;
        }
        ByteBuffer c = ByteBuffer.wrap(w.claim);
        long first = c.getLong();
        long last = c.getLong();
        long newest = Math.max(w.picture, w.sound);
        if (newest < last && System.nanoTime() - w.claimed < 3_000_000_000L) {
            return; // it may still be on its way
        }
        w.claim = null;
        if (newest < last) {
            directly(from, w, false); // too slow
            return;
        }
        MessageDigest all = sha();
        boolean whole = true;
        for (long n = first; n <= last && whole; n++) {
            byte[] d = w.digests.get(n);
            whole = d != null;
            if (whole) {
                all.update(d);
            }
        }
        w.digests.keySet().removeIf(n -> n <= last);
        if (!whole) {
            if (++w.gaps > 5) { // the first ones are never whole
                directly(from, w, false);
            }
        } else if (MessageDigest.isEqual(all.digest(), Arrays.copyOfRange(c.array(), 16, 48))) {
            w.gaps = 0;
        } else {
            directly(from, w, true);
        }
    }

    private void piece(Person from, Watched w, byte[] piece) {
        long n = Fan.number(piece);
        char kind = Fan.kind(piece);
        switch (kind) {
            case 'V', 'K' -> {
                if (n <= w.picture) {
                    return;
                }
                w.picture = n;
                listener.video(from, Fan.data(piece), Fan.recorded(piece));
            }
            case 'A' -> {
                if (n <= w.sound) {
                    return;
                }
                w.sound = n;
                listener.sound(from, Fan.data(piece), Fan.recorded(piece));
            }
            case 'H' -> {
                if (w.head) {
                    return;
                }
                w.head = true;
                listener.sound(from, Fan.data(piece), Fan.recorded(piece));
            }
            default -> {
                return;
            }
        }
    }

    // ---- the circle

    void joined(Person who) {
        told.remove(who); // perhaps connected anew
        check();
    }

    /** This person shares nothing any more. */
    private void ended(Person who) {
        alive.remove(who);
        draw.remove(who);
        if (sharing.remove(who) != null) {
            watching.remove(who);
            listener.takeFrom(who, null);
            listener.stopped(who);
        }
    }

    synchronized void changed() {
        List<Person> there = circle.people();
        for (Person p : List.copyOf(sharing.keySet())) {
            if (!there.contains(p)) {
                ended(p);
            }
        }
        told.retainAll(there);
        peers.keySet().retainAll(there);
        List<Person> gone = new ArrayList<>(order);
        gone.removeAll(there);
        gone.forEach(this::leaves);
    }

    synchronized void received(Person who, byte[] m) {
        if (m.length == 0) {
            return;
        }
        byte[] data = Arrays.copyOfRange(m, 1, m.length);
        alive.computeIfPresent(who, (p, at) -> now());
        switch (m[0]) {
            case 'J' -> {
                Info i = data.length > 100 ? null : Info.of(new String(data, StandardCharsets.UTF_8));
                if (i != null) {
                    if (!i.equals(sharing.get(who))) {
                        m = m.clone();
                        m[0] = 'I';
                        received(who, m);
                    }
                    alive.put(who, now());
                }
            }
            case 'I' -> {
                Info i = data.length > 100 ? null : Info.of(new String(data, StandardCharsets.UTF_8));
                if (i != null) {
                    sharing.put(who, i);
                    watching.remove(who);
                    listener.takeFrom(who, null);
                    listener.shares(who, i);
                } else {
                    ended(who);
                }
            }
            case 'N' -> ended(who);
            case 'P' -> {
                Preview p = sharing.containsKey(who) ? Preview.unpack(data) : null;
                if (p != null) {
                    listener.preview(who, p);
                }
            }
            case 'C' -> peers.put(who, new Peer(data.length == 1 && data[0] == '1'));
            case 'W', 'B' -> {
                if (own != null && allowed.test(who)) {
                    tree.failed(who, m[0] == 'B', now());
                    boolean fresh = !order.contains(who);
                    if (fresh) {
                        order.add(who);
                    }
                    fan.add(who, peers.containsKey(who));
                    if (fresh) {
                        if (pointing) {
                            mayPoint(who);
                        }
                        listener.viewersChanged();
                    }
                }
            }
            case 'U' -> leaves(who);
            case 'O' -> {
                if (order.contains(who) && tree.arrived(who)) {
                    fan.remove(who);
                    listener.viewersChanged();
                }
            }
            case 'R', 'r' -> {
                Person to = person(who, data);
                if (to != null && watching.containsKey(who)) {
                    listener.passOn(who, to, m[0] == 'R');
                }
            }
            case 'T' -> {
                Person relay = person(who, data);
                if (relay != null && watching.containsKey(who)) {
                    listener.takeFrom(who, relay);
                }
            }
            case 'D' -> {
                Watched w = watching.get(who);
                if (w != null && w.relay != null && data.length == 48 && w.claim == null) {
                    w.claim = data;
                    w.claimed = System.nanoTime();
                }
            }
            case 'S' -> {
                Watched w = watching.get(who);
                if (w != null && m.length >= Fan.HEAD) {
                    listener.piece(who, m);
                    piece(who, w, m);
                }
            }
            case 'L' -> {
                if (watching.containsKey(who) && data.length <= 1) {
                    if (data.length == 1 && (data[0] & KINDS) != 0) {
                        knowKinds.add(who);
                    } else {
                        knowKinds.remove(who);
                    }
                    if (data.length == 1 && (data[0] & KINDS) != 0 && (data[0] & SEEN) != 0) {
                        draw.add(who);
                    } else {
                        draw.remove(who);
                    }
                    listener.pointing(who, data.length == 0 ? -1 : Math.floorMod(data[0], Pointers.COLOURS));
                }
            }
            case 'M' -> {
                Hand h = hands.get(who);
                if (h != null && order.contains(who)) {
                    if (now() - h.second > 1) {
                        h.second = now();
                        h.count = 0;
                    }
                    if (data.length == 0) {
                        unpoint(who);
                    } else if ((data.length == 4 || data.length == 5) && h.count++ < POINTS) {
                        h.there = true;
                        pointer(who, h, Arrays.copyOf(data, 4), kind(data.length == 4 ? 0 : data[4]));
                    }
                }
            }
            case 'm' -> {
                if (watching.containsKey(who) && !draw.contains(who) && data.length >= 5 && data.length < 200) {
                    String name = data.length < 9 ? "" : new String(data, 9, data.length - 9, StandardCharsets.UTF_8).replaceAll("[\\p{Cntrl}\\p{Cf}]", "");
                    listener.pointer(who, ByteBuffer.wrap(data).getInt(), name, Math.floorMod(data[4], Pointers.COLOURS), place(data, 5),
                            kind(data[4] / Pointers.COLOURS));
                }
            }
            case 'V' -> {
                if (watching.containsKey(who)) {
                    listener.video(who, data, -1);
                }
            }
            case 'A' -> {
                if (watching.containsKey(who)) {
                    listener.sound(who, data, -1);
                }
            }
            default -> { }
        }
    }

    private static MessageDigest sha() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] message(char kind, String text) {
        return message(kind, text.getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] message(char kind, byte[] data) {
        byte[] m = new byte[data.length + 1];
        m[0] = (byte) kind;
        System.arraycopy(data, 0, m, 1, data.length);
        return m;
    }
}
