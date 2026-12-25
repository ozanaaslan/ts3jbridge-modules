package com.github.ozanaaslan.ts3jbridge.video;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.ozanaaslan.ts3jbridge.direct.Circle;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class VideoTest {

    private static byte[] unit(int type, int size, boolean longStart) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(longStart ? new byte[] {0, 0, 0, 1, 9, 16} : new byte[] {0, 0, 1, 9, 16});
        o.writeBytes(new byte[] {0, 0, 1, (byte) (0x60 | type)});
        for (int i = 0; i < size; i++) {
            o.write(i % 200 + 5);
        }
        return o.toByteArray();
    }

    private static void chunk(ByteArrayOutputStream o, String name, byte[] data) {
        o.writeBytes(name.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        o.writeBytes(java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(data.length).array());
        o.writeBytes(data);
        if (data.length % 2 == 1) {
            o.write(0);
        }
    }

    @Test
    void picturesAreCutAnywhere() {
        List<byte[]> units = List.of(unit(5, 300, true), unit(1, 10, true), unit(1, 999, false), unit(5, 40, true), unit(1, 1, true));
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.writeBytes("RIFF....AVI LIST....hdrl and so on LIST....movi".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        for (byte[] u : units) {
            chunk(all, "00dc", u);
            chunk(all, "00dc", new byte[0]); // nothing new
            chunk(all, "JUNK", new byte[7]);
        }
        for (int step : new int[] {1, 2, 3, 7, 100, 5000}) {
            List<byte[]> got = new ArrayList<>();
            Units.Avi cut = new Units.Avi(got::add);
            byte[] data = all.toByteArray();
            for (int i = 0; i < data.length; i += step) {
                byte[] part = java.util.Arrays.copyOfRange(data, i, Math.min(data.length, i + step));
                cut.add(part, part.length);
            }
            assertEquals(units.size(), got.size()); // the last one does not wait for another
            for (int i = 0; i < got.size(); i++) {
                assertArrayEquals(units.get(i), got.get(i));
            }
        }
        assertTrue(Units.isKey(units.get(0)));
        assertFalse(Units.isKey(units.get(1)));
        assertFalse(Units.isKey(new byte[] {0, 0, 1}));
    }

    @Test
    void whereAViewerCanBegin() {
        assertTrue(Compression.H265.isKey(new byte[] {0, 0, 0, 1, 0x46, 1, 0x50, 0, 0, 1, 0x40, 1, 9, 0, 0, 1, 0x26, 1, 5}));
        assertFalse(Compression.H265.isKey(new byte[] {0, 0, 0, 1, 0x46, 1, 0x50, 0, 0, 1, 2, 1, 9}));
        assertTrue(Compression.AV1.isKey(new byte[] {0x12, 0, 0x0A, 1, 5, 0x32, 1, 7}));
        assertFalse(Compression.AV1.isKey(new byte[] {0x12, 0, 0x32, 1, 7}));
        assertFalse(Compression.AV1.isKey(new byte[] {0x12, (byte) 255, (byte) 255, (byte) 255, (byte) 255, (byte) 255, (byte) 255, (byte) 255, (byte) 255}));
        assertTrue(Compression.LOSSLESS.isKey(new byte[] {(byte) 0xA2, 0x49})); // profile 1
        assertFalse(Compression.LOSSLESS.isKey(new byte[] {(byte) 0xA6, 0x49}));
        for (Compression c : Compression.values()) {
            for (byte[] odd : new byte[][] {{}, {0}, {(byte) 255}, {0, 0, 1}, {0, 0, 0, 1}}) {
                assertFalse(c.isKey(odd), c.toString());
            }
        }
    }

    @Test
    void previewsArriveAsTheyWereAndNothingElseDoes() {
        java.util.Random random = new java.util.Random(1);
        byte[] points = new byte[Preview.size(224, 126)];
        random.nextBytes(points);
        Preview p = Preview.unpack(new Preview(224, 126, points).pack());
        assertArrayEquals(points, p.points());
        assertEquals(224, p.image().getWidth());
        byte[] white = new byte[Preview.size(16, 8)];
        java.util.Arrays.fill(white, 0, 128, (byte) 235);
        java.util.Arrays.fill(white, 128, white.length, (byte) 128);
        byte[] small = new Preview(16, 8, white).pack();
        assertTrue(small.length < 40);
        assertEquals(0xFFFFFFFF, Preview.unpack(small).image().getRGB(5, 5));
        assertNull(Preview.unpack(java.util.Arrays.copyOf(small, small.length - 4)));
        for (int i = 0; i < 2000; i++) {
            byte[] odd = small.clone();
            odd[random.nextInt(odd.length)] = (byte) random.nextInt();
            Preview.unpack(odd); // whatever it is, it does no harm
        }
    }

    @Test
    void automaticFollowsTheConnections() {
        Person ben = new Person(1, 2, "b", "Ben");
        Person eve = new Person(1, 3, "e", "Eve");
        Person kim = new Person(1, 4, "k", "Kim");
        Automatic a = new Automatic(Quality.usual());
        int begin = a.now().kilobits();
        long left = 0;
        for (int i = 0; i < 60; i++) { // one of three is slow: they get fewer pictures, the others do not suffer
            assertFalse(a.look(List.of(new Fan.Flow(ben, 0, 0, 0), new Fan.Flow(eve, 0, ++left, 900_000), new Fan.Flow(kim, 0, 0, 0))));
        }
        int down = 0;
        for (int i = 0; i < 60; i++) {
            down += a.look(List.of(new Fan.Flow(eve, 0, ++left, 900_000))) ? 1 : 0;
        }
        assertEquals(3, down);
        assertEquals(500, a.now().kilobits());
        List<Integer> seen = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            if (a.look(List.of(new Fan.Flow(eve, 0, left, 0)))) {
                seen.add(a.now().kilobits());
            }
        }
        assertEquals(List.of(1000, 2000, 3000, 5000, 8000), seen);
        a = new Automatic(Quality.usual());
        int changes = 0;
        for (int i = 0; i < 600; i++) { // 3000 is all that goes through
            changes += a.look(List.of(a.now().kilobits() > begin ? new Fan.Flow(eve, 0, ++left, 900_000) : new Fan.Flow(eve, 0, left, 0))) ? 1 : 0;
        }
        assertTrue(changes <= 12, "changed " + changes + " times");
        assertFalse(new Quality(720, 30, 3000, Quality.Encoder.AUTO, 128, false, Compression.LOSSLESS, true).follows());
    }

    @Test
    void pictureAndSoundWaitForEachOther() {
        Sync s = new Sync();
        for (int t = 0; t < 3000; t += 20) { // the sound needs 80 ms, pictures 150 to 180
            s.sound(t, t + 80, t + 80);
            s.picture(t, t + 100, t + 150 + t % 40);
        }
        assertEquals(170, s.due(5000) - 5000, 1);
        s.picture(3000, 3900, 3950); // one was held up: nobody waits for that
        assertEquals(170, s.due(5000) - 5000, 1);
        for (int t = 4000; t < 30_000; t += 20) { // pictures are faster now
            s.sound(t, t + 80, t + 80);
            s.picture(t, t + 40, t + 60);
        }
        assertEquals(80, s.due(5000) - 5000, 1);
        Sync late = new Sync();
        for (int t = 0; t < 500; t += 33) {
            late.picture(t, 60_000, 60_045); // what was missed comes at once
        }
        assertTrue(late.due(499) <= 60_300);
        late.picture(60_000, 60_040, 60_085);
        assertEquals(85, late.due(0), 1);
    }

    private static List<String> taken(Net net, Net.Member of) {
        net.run();
        List<String> all = List.copyOf(of.points);
        of.points.clear();
        return all;
    }

    @Test
    void whatWasNotHeardIsSaidAgain() {
        Net net = new Net();
        Net.Member host = net.new Member(1, false);
        Net.Member a = net.new Member(2, false);
        host.exchange.share(SMALL, 3000);
        host.lines.get("video").circle.offer();
        net.run();
        host.exchange.check();
        net.run();
        assertEquals(java.util.Set.of(host.me), a.exchange.sharing().keySet());
        byte[] still = ("J" + SMALL).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        a.exchange.received(host.me, "N".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(a.exchange.sharing().isEmpty());
        a.exchange.received(host.me, still); // as if the beginning had been lost
        assertEquals(java.util.Map.of(host.me, SMALL), a.exchange.sharing());
        a.exchange.check();
        assertEquals(1, a.exchange.sharing().size());
        host.exchange.stop();
        net.run();
        assertTrue(a.exchange.sharing().isEmpty());
    }

    @Test
    void whatIsAlreadyInThePictureIsNotDrawnTwice() {
        Net net = new Net();
        Net.Member host = net.new Member(1, false);
        Net.Member a = net.new Member(2, false);
        Net.Member b = net.new Member(3, false);
        host.exchange.share(SMALL, 3000);
        host.lines.get("video").circle.offer();
        net.run();
        host.exchange.check();
        net.run();
        a.exchange.watch(host.me, true);
        b.exchange.watch(host.me, true);
        host.exchange.pointing(true);
        assertEquals(List.of("may 0"), taken(net, a));
        taken(net, b);
        host.exchange.drawn(true);
        taken(net, a);
        taken(net, b);
        a.exchange.point(host.me, new java.awt.geom.Point2D.Double(0.5, 0.25), Pointers.Kind.LOOKS);
        assertEquals(List.of("own 2 P2 0 50,25 LOOKS"), taken(net, host));
        assertEquals(List.of(), taken(net, b));
        host.exchange.drawn(false);
        taken(net, a);
        taken(net, b);
        a.exchange.point(host.me, new java.awt.geom.Point2D.Double(0.5, 0.25), Pointers.Kind.LOOKS);
        assertEquals(List.of("P1 2 P2 0 50,25 LOOKS"), taken(net, b));
    }

    @Test
    void onlyWhatChangedIsDrawn() {
        int[] shown = new int[100 * 50];
        int[] next = shown.clone();
        assertNull(Screen.take(next, shown, 100));
        next[10 * 100 + 20] = 1;
        next[30 * 100 + 5] = 2;
        next[20 * 100 + 60] = 3;
        assertEquals(new java.awt.Rectangle(5, 10, 56, 21), Screen.take(next, shown, 100));
        org.junit.jupiter.api.Assertions.assertArrayEquals(next, shown);
        java.util.Arrays.fill(next, 7);
        assertEquals(new java.awt.Rectangle(0, 0, 100, 50), Screen.take(next, shown, 100));
    }

    @Test
    void viewersPointOnlyIfTheyMay() {
        Net net = new Net();
        Net.Member host = net.new Member(1, false);
        Net.Member a = net.new Member(2, false);
        Net.Member b = net.new Member(3, false);
        Net.Member c = net.new Member(4, false);
        host.exchange.share(SMALL, 3000);
        host.lines.get("video").circle.offer();
        net.run();
        host.exchange.check();
        net.run();
        a.exchange.watch(host.me, true);
        b.exchange.watch(host.me, true);
        assertEquals(List.of(), taken(net, a), "not before the host allows it");
        a.exchange.point(host.me, new java.awt.geom.Point2D.Double(0.5, 0.25), Pointers.Kind.LOOKS);
        assertEquals(List.of(), taken(net, host));
        assertEquals(List.of(), taken(net, b));

        host.exchange.pointing(true);
        assertEquals(List.of("may 0"), taken(net, a));
        assertEquals(List.of("may 1"), taken(net, b), "another colour");
        a.exchange.point(host.me, new java.awt.geom.Point2D.Double(0.5, 0.25), Pointers.Kind.LOOKS);
        assertEquals(List.of("own 2 P2 0 50,25 LOOKS"), taken(net, host));
        assertEquals(List.of("P1 2 P2 0 50,25 LOOKS"), taken(net, b));
        assertEquals(List.of(), taken(net, a), "nobody gets the own one back");
        for (Pointers.Kind kind : Pointers.Kind.values()) {
            a.exchange.point(host.me, new java.awt.geom.Point2D.Double(1, 0), kind);
            assertEquals(List.of("own 2 P2 0 100,0 " + kind), taken(net, host));
            assertEquals(List.of("P1 2 P2 0 100,0 " + kind), taken(net, b));
        }
        c.exchange.point(host.me, new java.awt.geom.Point2D.Double(0.5, 0.25), Pointers.Kind.LOOKS);
        assertEquals(List.of(), taken(net, host), "who does not watch cannot point");
        for (int i = 0; i < 300; i++) {
            b.exchange.point(host.me, new java.awt.geom.Point2D.Double(i / 300.0, 1), Pointers.Kind.LOOKS);
        }
        assertTrue(taken(net, a).size() <= 80, "not more than the others can bear");

        a.exchange.watch(host.me, false);
        assertEquals(List.of("own 2 P2 0 gone"), taken(net, host).subList(40, 41));
        taken(net, b);
        host.exchange.pointing(false);
        assertEquals(List.of("P1 3 P3 1 gone", "may -1").subList(1, 2), taken(net, b));
        b.exchange.point(host.me, new java.awt.geom.Point2D.Double(0, 0), Pointers.Kind.LOOKS);
        assertEquals(List.of("own 3 P3 1 gone"), taken(net, host));
        host.exchange.pointing(true);
        host.exchange.stop();
        host.exchange.share(SMALL, 3000);
        taken(net, b);
        b.exchange.watch(host.me, true);
        assertEquals(List.of(), taken(net, b), "each video needs a new yes");
    }

    @Test
    void pointersFadeAway() {
        Pointers p = new Pointers();
        java.awt.Rectangle all = new java.awt.Rectangle(0, 0, 1000, 500);
        Pointers.Kind points = Pointers.Kind.POINTS;
        Pointers.Kind looks = Pointers.Kind.LOOKS;
        p.move(1, "Kim", 0, 0.1, 0.1, looks, 1);
        p.move(1, "Kim", 0, 0.5, 0.1, looks, 40);
        assertTrue(p.any(100));
        assertTrue(p.bounds(all, 20, 100).contains(500, 50));
        assertFalse(p.bounds(all, 20, 100).contains(100, 50), "only looking leaves no trail");
        assertTrue(p.any(3900), "the arrow stays for a while");
        assertFalse(p.any(4500));

        p.move(1, "Kim", 0, 0.1, 0.1, points, 5000);
        p.move(1, "Kim", 0, 0.5, 0.1, points, 5040);
        assertTrue(p.bounds(all, 20, 5100).contains(100, 50), "the trail");
        assertTrue(p.any(60_000), "who holds the button still points");
        assertFalse(p.bounds(all, 20, 60_000).contains(100, 50));
        p.move(1, "Kim", 0, 0.5, 0.1, looks, 60_100);
        assertTrue(p.any(63_000));
        assertFalse(p.any(65_000));
        p.move(1, "Kim", 0, 0.2, 0.1, points, 70_000);
        p.gone(1, 70_100);
        assertTrue(p.any(70_200));
        assertFalse(p.any(71_600), "whoever leaves does not point for ever");

        p.move(-1, null, 0, 0.2, 0.1, looks, 80_000); // the user, who sees the own mouse
        assertFalse(p.any(80_100));
        p.move(-1, null, 0, 0.2, 0.1, Pointers.Kind.MARKS, 81_000);
        assertTrue(p.any(83_900), "a marked place stays, so that everybody finds it");
        assertTrue(p.bounds(all, 20, 83_900).contains(200, 50));
        assertFalse(p.any(84_100));
    }

    @Test
    void pointersGlide() {
        Pointers p = new Pointers();
        java.awt.Rectangle all = new java.awt.Rectangle(0, 0, 10_000, 1000);
        java.util.Random random = new java.util.Random(1);
        double next = 0;
        double before = -1;
        double sent = 0;
        List<Double> ways = new ArrayList<>();
        for (int now = 1; now < 1000; now += 16) { // the mouse moves evenly, but its places arrive in between and unevenly
            while (next < now) {
                p.move(1, "Kim", 0, sent / 1000, 0.5, Pointers.Kind.LOOKS, next + 1);
                sent = next;
                next += 25 + random.nextInt(11);
            }
            assertTrue(p.any(now));
            double at = p.bounds(all, 20, now).x + 20;
            if (before >= 0 && now > 250) {
                ways.add(at - before);
            }
            before = at;
        }
        assertTrue(ways.stream().allMatch(w -> w > 90 && w < 240), "160 are right, without gliding it is 0 or 300: " + ways);
        p.any(1300);
        assertEquals(sent * 10, p.bounds(all, 20, 1300).x + 20, 350, "and it gets there");
    }

    @Test
    void videosShareTheSpace() {
        assertEquals(List.of(new java.awt.Rectangle(0, 0, 1600, 900)), Stage.arrange(1, 0, 1600, 900));
        for (int n = 1; n < 12; n++) {
            for (int large = -1; large < n; large++) {
                for (int[] size : new int[][] {{1600, 900}, {500, 900}, {900, 500}, {300, 260}}) {
                    List<java.awt.Rectangle> all = Stage.arrange(n, large, size[0], size[1]);
                    assertEquals(n, all.size());
                    for (java.awt.Rectangle a : all) {
                        assertTrue(!a.isEmpty() && new java.awt.Rectangle(0, 0, size[0], size[1]).contains(a), n + " " + large + " " + a);
                        assertTrue(all.stream().noneMatch(b -> b != a && b.intersects(a)), n + " " + large + " " + all);
                        assertTrue(large < 0 || a.width * a.height <= all.get(large).width * all.get(large).height);
                    }
                }
            }
        }
        List<java.awt.Rectangle> four = Stage.arrange(4, -1, 1606, 906);
        assertEquals(new java.awt.Rectangle(806, 456, 800, 450), four.get(3));
    }

    /** People in one channel, all in this program. What they send arrives when {@link #run} is called. */
    private static final class Net {
        final java.util.ArrayDeque<Runnable> post = new java.util.ArrayDeque<>();
        final List<Member> all = new ArrayList<>();
        final java.util.Map<String, Long> bytes = new java.util.TreeMap<>();

        void run() {
            while (!post.isEmpty()) {
                post.remove().run();
            }
        }

        final class Line {
            final Member of;
            final String kind;
            java.util.function.BiConsumer<Person, byte[]> data;
            java.util.function.Consumer<Person> join;
            Runnable change = () -> { };
            java.util.function.Predicate<Person> hidden = p -> false;
            boolean offering;
            final java.util.Set<Person> people = new java.util.LinkedHashSet<>();
            final Circle circle;

            Line(Member of, String kind) {
                this.of = of;
                this.kind = kind;
                circle = (Circle) Proxy.newProxyInstance(VideoTest.class.getClassLoader(), new Class<?>[] {Circle.class}, (p, m, a) -> switch (m.getName()) {
                    case "waiting" -> 0L;
                    case "people" -> List.copyOf(people);
                    case "isOffering" -> offering;
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "server" -> 1L;
                    case "hideFrom" -> {
                        hidden = (java.util.function.Predicate<Person>) a[0];
                        yield p;
                    }
                    case "onData" -> {
                        data = (java.util.function.BiConsumer<Person, byte[]>) a[0];
                        yield p;
                    }
                    case "onJoin" -> {
                        join = (java.util.function.Consumer<Person>) a[0];
                        yield p;
                    }
                    case "onChange" -> {
                        change = (Runnable) a[0];
                        yield p;
                    }
                    case "offer" -> {
                        offering = true;
                        post.add(() -> all.stream().filter(o -> o != of && !hidden.test(o.me) && !people.contains(o.me)).forEach(o -> connect(this, o)));
                        yield null;
                    }
                    case "withdraw" -> {
                        offering = false;
                        yield null;
                    }
                    case "send" -> {
                        for (Person to : a.length < 2 ? List.<Person>of() : a[0] instanceof java.util.Collection<?> c ? (java.util.Collection<Person>) c : List.of((Person) a[0])) {
                            if (!people.contains(to)) {
                                continue;
                            }
                            byte[] b = (byte[]) a[1];
                            bytes.merge(of.me.name() + ">" + to.name(), (long) b.length, Long::sum);
                            post.add(() -> all.stream().filter(o -> o.me.equals(to)).findFirst().ifPresent(o -> {
                                Line l = o.lines.get(kind);
                                if (l != null && l.people.contains(of.me)) {
                                    l.data.accept(of.me, of.changes && b.length > 40 ? changed(b) : b);
                                }
                            }));
                        }
                        yield null;
                    }
                    case "close" -> {
                        of.lines.remove(kind);
                        List.copyOf(people).forEach(o -> cut(of.me, o, kind));
                        yield null;
                    }
                    default -> null;
                });
            }
        }

        private static byte[] changed(byte[] b) {
            byte[] c = b.clone();
            c[c.length - 1] ^= 1;
            return c;
        }

        void connect(Line from, Member to) {
            Line other = to.line(from.kind);
            if (from.kind.equals("videorelay")) {
                to.relay.accepted(other.circle);
            }
            from.people.add(to.me);
            other.people.add(from.of.me);
            from.join.accept(to.me);
            other.join.accept(from.of.me);
        }

        void cut(Person a, Person b, String kind) {
            for (Member m : all) {
                Line l = m.lines.get(kind);
                if (l != null && (m.me.equals(a) && l.people.remove(b) || m.me.equals(b) && l.people.remove(a))) {
                    l.change.run();
                }
            }
        }

        final class Member {
            final Person me;
            final java.util.Map<String, Line> lines = new java.util.HashMap<>();
            final List<String> got = new ArrayList<>();
            final List<String> points = new ArrayList<>();
            final Relay relay;
            final Exchange exchange;
            boolean changes;

            Member(int id, boolean helps) {
                me = new Person(1, id, "u" + id, "P" + id);
                all.add(this);
                Exchange[] x = new Exchange[1];
                relay = new Relay(() -> line("videorelay").circle, new Relay.Got() {
                    @Override
                    public void piece(Person from, Person by, byte[] piece) {
                        x[0].passed(from, by, piece);
                    }

                    @Override
                    public void lost(Person from) {
                        x[0].relayLost(from);
                    }
                });
                relay.help(helps);
                Line line = line("video");
                x[0] = new Exchange(line.circle, p -> true, new Exchange.Listener() {
                    @Override
                    public void shares(Person who, Exchange.Info info) { }

                    @Override
                    public void stopped(Person who) { }

                    @Override
                    public void preview(Person who, Preview picture) {
                        got.add("preview");
                    }

                    @Override
                    public void video(Person who, byte[] unit, int recorded) {
                        got.add("v" + unit[unit.length - 1]);
                    }

                    @Override
                    public void sound(Person who, byte[] pages, int recorded) {
                        got.add("s" + pages[0]);
                    }

                    @Override
                    public void viewersChanged() { }

                    @Override
                    public void pointing(Person on, int colour) {
                        points.add("may " + colour);
                    }

                    @Override
                    public void pointer(Person on, int who, String name, int colour, java.awt.geom.Point2D at, Pointers.Kind kind) {
                        points.add((on == null ? "own" : on.name()) + " " + who + " " + name + " " + colour + (at == null ? " gone" : " " + Math.round(at.getX() * 100) + "," + Math.round(at.getY() * 100) + " " + kind));
                    }

                    @Override
                    public void passOn(Person from, Person to, boolean on) {
                        relay.passOn(from, to, on, 8000);
                    }

                    @Override
                    public void takeFrom(Person from, Person by) {
                        relay.takeFrom(from, by);
                    }

                    @Override
                    public void piece(Person from, byte[] piece) {
                        relay.piece(from, piece);
                    }
                });
                exchange = x[0];
                exchange.relays(helps);
                line.circle.onData(exchange::received).onJoin(exchange::joined).onChange(exchange::changed);
            }

            Line line(String kind) {
                return lines.computeIfAbsent(kind, k -> new Line(this, k));
            }
        }
    }

    private static final Exchange.Info SMALL = new Exchange.Info(1280, 720, true, "SCREEN", Compression.H264);

    /** Number {@code n} of the video: every tenth is a whole picture. */
    private static void show(Net net, Net.Member from, int n) {
        byte[] u = unit(n % 10 == 0 ? 5 : 1, 1000, true);
        u[u.length - 1] = (byte) n;
        from.exchange.video(u, 20 * n);
        from.exchange.sound(new byte[] {(byte) n}, 20 * n);
        net.run();
        if (n % 5 == 0) {
            net.all.forEach(m -> m.exchange.check());
            net.run();
        }
    }

    private static void assertWhole(Net.Member m, int from, int to) {
        List<String> pictures = m.got.stream().filter(g -> g.startsWith("v")).toList();
        List<String> want = new ArrayList<>();
        for (int i = from; i <= to; i++) {
            want.add("v" + (byte) i);
        }
        assertEquals(want, pictures, m.me.name());
        List<String> sound = m.got.stream().filter(g -> g.startsWith("s")).toList();
        assertTrue(to < 30 || sound.size() > to - from, "sound missing for " + m.me.name());
        assertEquals(sound.size(), new java.util.HashSet<>(sound).size(), "sound twice for " + m.me.name());
    }

    private static Net channel(int people, java.util.function.IntPredicate helps) {
        Net net = new Net();
        for (int i = 1; i <= people; i++) {
            net.new Member(i, helps.test(i));
        }
        Net.Member a = net.all.get(0);
        a.exchange.share(SMALL, 5000);
        a.line("video").circle.offer();
        net.run();
        a.exchange.soundHead(new byte[] {120});
        net.all.stream().skip(1).forEach(m -> m.exchange.watch(a.me, true));
        net.run();
        return net;
    }

    @Test
    void viewersPassTheVideoOnWithoutAGap() {
        Net net = channel(7, i -> i == 2 || i == 3);
        Net.Member a = net.all.get(0);
        for (int n = 0; n < 60; n++) {
            show(net, a, n);
        }
        net.all.stream().skip(1).forEach(m -> assertWhole(m, 0, 59));
        assertEquals(6, a.exchange.viewers().size());
        assertEquals(4, a.exchange.passedOn());
        net.bytes.clear();
        for (int n = 60; n < 100; n++) {
            show(net, a, n);
        }
        net.all.stream().skip(1).forEach(m -> assertWhole(m, 0, 99));
        long toOne = 40 * 1000;
        long all = net.bytes.entrySet().stream().filter(e -> e.getKey().startsWith("P1>")).mapToLong(java.util.Map.Entry::getValue).sum();
        assertTrue(all < 2.5 * toOne, "sent " + all); // two instead of six
    }

    @Test
    void whenAHelperGoesOrCheatsItComesDirectlyAgain() {
        for (boolean cheats : new boolean[] {false, true}) {
            Net net = channel(4, i -> i == 2);
            Net.Member a = net.all.get(0);
            for (int n = 0; n < 40; n++) {
                show(net, a, n);
            }
            assertEquals(1, a.exchange.passedOn());
            Net.Member helper = net.all.get(1);
            if (cheats) {
                helper.changes = true;
                for (int n = 40; n < 60; n++) {
                    show(net, a, n);
                }
            } else {
                helper.relay.help(false);
                helper.exchange.relays(false);
                net.run();
            }
            assertEquals(0, a.exchange.passedOn(), cheats ? "cheats" : "gone");
            net.all.stream().skip(2).forEach(m -> m.got.clear());
            for (int n = 70; n < 100; n++) {
                show(net, a, n);
            }
            net.all.stream().skip(2).forEach(m -> assertWhole(m, 70, 99));
            assertEquals(0, a.exchange.passedOn()); // not the same helper again
        }
    }

    @Test
    void whoBeginsWhileNothingMovesSeesTheLastPicture() {
        Net net = channel(3, i -> false);
        Net.Member a = net.all.get(0);
        Net.Member c = net.all.get(2);
        c.exchange.watch(a.me, false);
        net.run();
        for (int n = 0; n < 15; n++) {
            show(net, a, n);
        }
        c.got.clear();
        c.exchange.watch(a.me, true);
        net.run();
        assertWhole(c, 10, 14); // since the last whole picture
        a.exchange.preview(new Preview(2, 2, new byte[6]));
        net.run();
        assertFalse(c.got.contains("preview")); // who watches needs none
        c.exchange.watch(a.me, false);
        net.run();
        a.exchange.preview(new Preview(2, 2, new byte[6])); // the same again
        a.exchange.preview(new Preview(2, 2, new byte[] {1, 0, 0, 0, 0, 0}));
        net.run();
        assertEquals(1, c.got.stream().filter("preview"::equals).count());
    }

    @Test
    void onlySlowViewersGetTheSmallerPicture() {
        Person ben = new Person(1, 2, "b", "Ben");
        Person eve = new Person(1, 3, "e", "Eve");
        Map<Person, List<String>> got = new HashMap<>(Map.of(ben, new ArrayList<>(), eve, new ArrayList<>()));
        Map<Person, Long> waiting = new HashMap<>(Map.of(ben, 0L, eve, 0L));
        Map<Person, Long> last = new HashMap<>(Map.of(ben, 0L, eve, 0L));
        Fan fan = new Fan(new Fan.Line() {
            @Override
            public void send(Person to, byte[] m) {
                assertTrue(Fan.number(m) > last.put(to, Fan.number(m)), "viewers leave out what has no higher number");
                got.get(to).add(new String(Fan.data(m), java.nio.charset.StandardCharsets.US_ASCII));
            }

            @Override
            public long waiting(Person to) {
                return waiting.get(to);
            }
        });
        fan.rate(8000);
        fan.add(ben, true);
        fan.add(eve, true);
        long[] n = {0};
        java.util.function.BiConsumer<Character, String> large = (kind, name) -> fan.put(Fan.piece(++n[0], 0, kind, name.getBytes()));
        java.util.function.BiConsumer<Character, String> small = (kind, name) -> fan.putSmall(Fan.piece(n[0], 0, kind, name.getBytes()));
        large.accept('K', "K1");
        fan.small(eve, true);
        large.accept('V', "V2"); // there is no smaller one yet
        assertEquals(List.of("K1", "V2"), got.get(eve));
        fan.rateSmall(1000);
        waiting.put(eve, 900_000L);
        small.accept('K', "k1"); // too much is waiting
        large.accept('V', "V3");
        assertTrue(fan.waitsFor(true));
        assertFalse(fan.waitsFor(false));
        waiting.put(eve, 0L);
        small.accept('V', "v2");
        small.accept('K', "k3");
        small.accept('V', "v4");
        small.accept('V', "v5"); // more often than the large one: still higher numbers
        large.accept('V', "V4");
        assertEquals(List.of("K1", "V2", "k3", "v4", "v5"), got.get(eve));
        assertTrue(fan.isSmall(eve));
        assertTrue(fan.flows().stream().filter(f -> f.who().equals(eve)).findFirst().orElseThrow().small());
        fan.small(eve, false);
        large.accept('V', "V5");
        small.accept('V', "v6"); // goes on until the large one can begin
        assertTrue(fan.waitsFor(false));
        n[0] += 2; // sound
        large.accept('K', "K6");
        small.accept('V', "v7");
        large.accept('V', "V7");
        assertEquals(List.of("K1", "V2", "k3", "v4", "v5", "v6", "K6", "V7"), got.get(eve));
        assertEquals(List.of("K1", "V2", "V3", "V4", "V5", "K6", "V7"), got.get(ben));
        fan.small(eve, true); // nothing moves any more
        fan.still();
        assertEquals(List.of("k3", "v4", "v5", "v6", "v7"), got.get(eve).subList(8, 13));
        n[0] += 9;
        fan.rateSmall(0); // nobody makes it any more
        large.accept('K', "K8");
        assertEquals("K8", got.get(eve).get(13));
        assertFalse(fan.isSmall(eve));
    }

    @Test
    void whoIsSlowIsFoundAndGetsAnotherChance() {
        Person ben = new Person(1, 2, "b", "Ben");
        Person eve = new Person(1, 3, "e", "Eve");
        java.util.Set<Person> small = new java.util.HashSet<>();
        int[] changes = {0};
        Weak.Change change = (who, on) -> {
            changes[0]++;
            assertTrue(on ? small.add(who) : small.remove(who));
        };
        Weak w = new Weak();
        for (int i = 0; i < 900; i++) { // Eve can only take the smaller one
            long waits = small.contains(eve) ? 0 : 900_000;
            w.look(List.of(new Fan.Flow(ben, 0, 0, 0, false), new Fan.Flow(eve, 0, 0, waits, small.contains(eve))), 8000, 2000, true, change);
            assertTrue(i < 3 || changes[0] > 0);
        }
        assertFalse(small.contains(ben));
        assertTrue(changes[0] >= 5 && changes[0] <= 12, "changed " + changes[0] + " times");
        small.clear();
        changes[0] = 0;
        w = new Weak();
        for (int i = 0; i < 20; i++) { // too much for everybody: the large one gets less instead
            w.look(List.of(new Fan.Flow(ben, 0, 0, 900_000, false), new Fan.Flow(eve, 0, 0, 900_000, false)), 8000, 2000, true, change);
        }
        assertEquals(0, changes[0]);
        for (int i = 0; i < 20; i++) { // it cannot
            w.look(List.of(new Fan.Flow(ben, 0, 0, 900_000, small.contains(ben)), new Fan.Flow(eve, 0, 0, 900_000, small.contains(eve))), 8000, 2000, false, change);
        }
        assertEquals(2, small.size());
        Automatic a = new Automatic(Quality.usual());
        for (int i = 0; i < 20; i++) { // one of two is slow: only they get less
            assertFalse(a.look(List.of(new Fan.Flow(ben, 0, 0, 900_000), new Fan.Flow(eve, 0, 0, 100_000)), true));
        }
        Quality q = Quality.Preset.BEST.quality.smaller();
        assertEquals(List.of(540, 30, 2500), List.of(q.height(), q.rate(), q.kilobits()));
        assertNull(Quality.Preset.SAVING.quality.smaller());
        assertNull(Quality.Preset.BEST.quality.second(false).smaller());
        assertEquals(Quality.Preset.BEST, Quality.Preset.BEST.quality.second(false).preset());
        assertFalse(Quality.read(Quality.usual().second(false).save()).second());
    }

    @Test
    void whoGetsTheSmallerPictureDoesNotPassItOn() {
        Person ben = new Person(1, 2, "b", "Ben");
        Person eve = new Person(1, 3, "e", "Eve");
        List<String> said = new ArrayList<>();
        Tree tree = new Tree(new Tree.Orders() {
            @Override
            public void passOn(Person relay, Person child) { }

            @Override
            public void passOnNoMore(Person relay, Person child) {
                said.add(relay.name() + " " + child.name());
            }

            @Override
            public void takeFrom(Person child, Person relay) { }
        });
        tree.plan(List.of(ben, eve), 1, p -> p.equals(ben), p -> true, 0);
        assertTrue(tree.arrived(eve));
        assertEquals(List.of(eve), tree.weak(ben));
        assertEquals(List.of("Ben Eve"), said);
        assertTrue(tree.isEmpty());
    }

    @Test
    void piecesOfTheGraphicsCardAreCutAnywhere() {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(9 + 3 + 9 + 9 + 1).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put((byte) '0').putInt(12).putInt(3).put(new byte[] {1, 2, 3}).put((byte) 'P').putInt(5).putInt(0).put((byte) '1').putInt(700).putInt(1).put((byte) 9);
        for (int step : new int[] {1, 5, 31}) {
            List<String> got = new ArrayList<>();
            Units.Pieces cut = new Units.Pieces((kind, age, data) -> got.add(kind + " " + age + " " + java.util.Arrays.toString(data)));
            for (int i = 0; i < 31; i += step) {
                byte[] part = java.util.Arrays.copyOfRange(b.array(), i, Math.min(31, i + step));
                cut.add(part, part.length);
            }
            assertEquals(List.of("0 12 [1, 2, 3]", "P 5 []", "1 700 [9]"), got);
        }
    }

    @Test
    void whatTheHardwareCanDoIsKept() {
        assertNull(Hardware.read("", 5));
        assertNull(Hardware.read("3 5 w:999:1.0", 5));
        assertNull(Hardware.read("3 5 w:x", 5));
        assertNull(Hardware.read("3 5", 5));
        String known = null;
        for (int i = 0; i < 20 && known == null; i++) {
            Hardware h = Hardware.read("3 5 w:" + i + ":2.5 u:H265:dxva2 d:H265", 5);
            known = h == null ? null : h.save(5);
            if (h != null) {
                assertEquals("3 5 w:" + i + ":2.5 u:H265:dxva2 d:H265", known);
                assertEquals(1, h.ways(Compression.H264, Quality.Encoder.PROCESSOR).size());
                assertFalse(h.can(Compression.AV1));
                assertTrue(h.direct(Compression.H265, Quality.Encoder.AUTO));
                assertFalse(h.direct(Compression.H265, Quality.Encoder.PROCESSOR));
                assertFalse(h.direct(Compression.H264, Quality.Encoder.AUTO));
                assertEquals(List.of("-hwaccel", "dxva2"), h.unpacking(Compression.H265));
            }
        }
        assertNull(Hardware.read(known, java.util.concurrent.TimeUnit.DAYS.toMillis(8)));
    }

    @Test
    void soundIsCutIntoPages() {
        byte[] page = new byte[27 + 2 + 255 + 10];
        page[26] = 2;
        page[27] = (byte) 255;
        page[28] = 10;
        List<byte[]> got = new ArrayList<>();
        Units.Sound cut = new Units.Sound(got::add);
        for (int n = 0; n < 3; n++) {
            for (byte b : page) {
                cut.add(new byte[] {b}, 1);
            }
        }
        assertEquals(3, got.size());
        assertArrayEquals(page, got.get(2));
    }

    @Test
    void sizesFit() {
        assertArrayEquals(new int[] {1280, 720}, Quality.Preset.BALANCED.quality.fit(2560, 1440));
        assertArrayEquals(new int[] {1280, 366}, Quality.Preset.BALANCED.quality.fit(3440, 984));
        assertArrayEquals(new int[] {640, 480}, Quality.Preset.SHARP.quality.fit(640, 480));
        assertArrayEquals(new int[] {406, 720}, Quality.Preset.BALANCED.quality.fit(1080, 1920));
        assertNull(Exchange.Info.of("99999\t99999\t1\tSCREEN"));
        assertNull(Exchange.Info.of("1280\t720\t1\t<b>"));
        assertNull(Exchange.Info.of("1280\t720\t1\tSCREEN\tZIP"));
        assertEquals(Compression.LOSSLESS, Exchange.Info.of("1280\t720\t1\tSCREEN\tLOSSLESS").compression());
        assertEquals(new Exchange.Info(1280, 720, true, "SCREEN", Compression.H264), Exchange.Info.of("1280\t720\t1\tSCREEN"));
    }

    @Test
    void slowViewersGetFewerPicturesAndBeginWithAKey() {
        Person ben = new Person(1, 2, "b", "Ben");
        List<Character> sent = new ArrayList<>();
        long[] waiting = {0};
        Circle circle = (Circle) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Circle.class}, (p, m, a) -> switch (m.getName()) {
            case "waiting" -> waiting[0];
            case "send" -> {
                if (a.length == 2) {
                    byte[] d = (byte[]) a[1];
                    sent.add(d[0] == 'V' ? Units.isKey(d) ? 'K' : 'v' : (char) d[0]);
                }
                yield null;
            }
            case "people" -> List.of();
            default -> null;
        });
        Exchange x = new Exchange(circle, p -> true, none());
        x.received(ben, new byte[] {'W'});
        assertTrue(x.viewers().isEmpty()); // nothing to watch yet
        x.share(new Exchange.Info(1280, 720, false, "SCREEN", Compression.H264), 3000);
        x.video(unit(5, 9, true), 0);
        x.received(ben, new byte[] {'W'});
        x.video(unit(1, 9, true), 0);
        x.video(unit(5, 9, true), 0);
        x.video(unit(1, 9, true), 0);
        waiting[0] = 1_000_000;
        x.video(unit(1, 9, true), 0);
        x.video(unit(5, 9, true), 0);
        waiting[0] = 0;
        x.video(unit(1, 9, true), 0);
        x.video(unit(5, 9, true), 0);
        x.video(unit(1, 9, true), 0);
        assertEquals(List.of('K', 'v', 'K', 'v', 'K', 'v'), sent);
        assertEquals(3, x.flows().get(0).left());
        assertTrue(x.flows().get(0).sent() > 0);
        x.changed(); // Ben is gone
        assertTrue(x.viewers().isEmpty());
    }

    private static Exchange.Listener none() {
        return (Exchange.Listener) Proxy.newProxyInstance(VideoTest.class.getClassLoader(), new Class<?>[] {Exchange.Listener.class}, (p, m, a) -> null);
    }

    @Test
    void whoIsLeftOutGetsNoPicture() {
        Person ben = new Person(1, 2, "b", "Ben");
        Person eve = new Person(1, 3, "e", "Eve");
        List<String> sent = new ArrayList<>();
        java.util.Set<Person> out = new java.util.HashSet<>(List.of(eve));
        Circle circle = (Circle) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Circle.class}, (p, m, a) -> switch (m.getName()) {
            case "waiting" -> 0L;
            case "people" -> List.of(ben, eve);
            case "send" -> {
                for (Object to : a[0] instanceof java.util.Collection<?> c ? c : List.of(a[0])) {
                    sent.add(((Person) to).name() + (char) ((byte[]) a[1])[0]);
                }
                yield null;
            }
            default -> null;
        });
        Exchange x = new Exchange(circle, p -> !out.contains(p), none());
        x.share(new Exchange.Info(1280, 720, false, "SCREEN", Compression.H264), 3000);
        x.joined(eve);
        x.received(ben, new byte[] {'W'});
        x.received(eve, new byte[] {'W'});
        x.video(unit(5, 9, true), 0);
        assertEquals(List.of("BenI", "BenV"), sent);
        sent.clear();
        out.clear();
        out.add(ben);
        x.check();
        x.check();
        x.received(eve, new byte[] {'W'});
        x.video(unit(5, 9, true), 0);
        assertEquals(List.of("BenN", "EveI", "EveV", "EveV"), sent);
        assertEquals(List.of(eve), x.viewers());
        x.stop();
        assertEquals("EveN", sent.get(4));
        assertEquals(5, sent.size());
    }

    @Test
    void qualityIsKeptAndPresetsAreRecognised() {
        for (Quality.Preset p : Quality.Preset.values()) {
            assertEquals(p.quality, Quality.read(p.quality.save()));
            assertEquals(p, p.quality.with(Quality.Encoder.PROCESSOR, Compression.H265).preset());
            assertTrue(Quality.HEIGHTS.contains(p.quality.height()) && Quality.KILOBITS.contains(p.quality.kilobits()) && Quality.AUDIO.contains(p.quality.audio())
                    && Quality.RATES.contains(p.quality.rate()));
        }
        assertEquals(Quality.Preset.SHARP.quality, Quality.read("SHARP")); // from the first version
        for (String bad : List.of("", "SMOOTH", "720", "99999 1 1 AUTO 1 true", "720 30 3000 WHAT 128 true")) {
            assertEquals(Quality.usual(), Quality.read(bad));
        }
        assertEquals(null, new Quality(720, 30, 4000, Quality.Encoder.AUTO, 128, false).preset());
        assertEquals(4, Quality.Preset.BALANCED.quality.viewers(20, true));
        assertEquals(0, Quality.Preset.BALANCED.quality.viewers(3, true));
    }

    @Test
    void theUploadIsMeasured() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        }));
        java.util.concurrent.atomic.AtomicLong arrived = new java.util.concurrent.atomic.AtomicLong();
        server.createContext("/", e -> {
            byte[] b = new byte[25_000]; // 4 connections with 25 kB every 20 ms: at most 40 Mbit/s, less on a busy computer
            int n;
            try {
                while ((n = e.getRequestBody().readNBytes(b, 0, b.length)) > 0) {
                    arrived.addAndGet(n);
                    Thread.sleep(20);
                }
            } catch (InterruptedException x) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            double got = Upload.measure(java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"), 4000);
            double real = arrived.get() * 8 / 4_000_000.0;
            assertTrue(got > real * 0.5 && got < real * 1.7, "measured " + got + ", but " + real + " arrived");
        } finally {
            server.stop(0);
        }
        assertThrows(java.io.IOException.class, () -> Upload.measure(java.net.URI.create("http://127.0.0.1:1/"), 1000));
    }

    @Test
    void camerasOfLinux(@org.junit.jupiter.api.io.TempDir java.nio.file.Path folder) throws Exception {
        for (String[] c : new String[][] {{"video0", "0", "Webcam"}, {"video1", "1", "Webcam"}, {"video2", "0", "Capture card"}}) {
            java.nio.file.Path p = java.nio.file.Files.createDirectory(folder.resolve(c[0]));
            java.nio.file.Files.writeString(p.resolve("index"), c[1] + "\n");
            java.nio.file.Files.writeString(p.resolve("name"), c[2] + "\n");
        }
        var found = Tools.camerasOf(folder);
        assertEquals(java.util.List.of("/dev/video0", "/dev/video2"), found.stream().map(Source::id).toList());
        assertEquals("Capture card", found.get(1).title());
        assertEquals(0, Tools.camerasOf(folder.resolve("missing")).size());
    }

    @Test
    void volume() {
        byte[] s = {(byte) 0x18, (byte) 0xFC, (byte) 0xE8, 3}; // -1000, 1000
        Viewer.loudness(s, 0.5);
        assertArrayEquals(new byte[] {(byte) 0x0C, (byte) 0xFE, (byte) 0xF4, 1}, s);
    }
}
