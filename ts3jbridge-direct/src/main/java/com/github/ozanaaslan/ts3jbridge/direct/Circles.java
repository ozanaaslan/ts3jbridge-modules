package com.github.ozanaaslan.ts3jbridge.direct;

import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Who does what with whom. The first contact goes through TeamSpeak, which knows who somebody is:
 * <pre>
 *   Nova  → channel: offer            no address in it
 *   Ben   → Nova:    yes, address, secret    only after Ben agreed
 *   Nova  → Ben:     (direct) secret
 * </pre>
 * So nobody learns an address before both have agreed, and only the person who got the secret can use it.
 * Everything runs on one thread, except for reading and writing.
 */
final class Circles {

    /** TeamSpeak, as far as it is needed here. */
    interface Post {
        /** The user's channel, 0 without one. */
        long channel(long server);

        /** Everybody else in the user's channel. */
        List<Person> here(long server);

        int me(long server);

        void toChannel(long server, String text);

        void toPerson(Person to, String text);
    }

    /** The user. Answers may come on any thread. */
    interface User {
        void trust(Person who, String what, Consumer<Boolean> answer);

        void share(String what, Consumer<Boolean> answer);

        /** The question about this person is pointless now. */
        void forget(Person who, String what);

        boolean trusts(Person who);

        /** Nothing goes to them, and nothing from them is looked at. */
        boolean blocks(Person who);
    }

    interface NetSource {
        Net open() throws IOException;
    }

    record Kind(String what, Consumer<Circle> accepted) {}

    private record Key(String kind, long server, long channel) {}

    private record Offer(Key key, Person from) {}

    private record Expected(Key key, Person who, long until) {}

    /** The person without numbers: those are new after every connect. */
    private record Door(String kind, String id, String uid) {
        Door(String kind, String id, Person who) {
            this(kind, id, who.uid());
        }
    }

    private record Call(Person who, Consumer<Line> handler, long until) {}

    private static final long MOST_WAITING = 96L << 20; // bytes for one person; then the connection is too slow
    private static final long REST = TimeUnit.SECONDS.toNanos(60);

    private final Post post;
    private final User user;
    private final NetSource source;
    private final Logger log;
    private final ScheduledExecutorService worker;
    private final SecureRandom random = new SecureRandom();

    private final Map<String, Kind> kinds = new HashMap<>();
    private final Map<Key, Ring> rings = new LinkedHashMap<>();
    private final Set<Offer> offers = new LinkedHashSet<>();
    private final Set<Offer> asking = new HashSet<>();
    private final Set<Offer> declined = new HashSet<>();
    private final Map<String, Expected> expected = new HashMap<>();
    private final Map<Door, Consumer<Line>> doors = new HashMap<>(); // whom modules let connect
    private final Map<String, Call> calls = new HashMap<>();         // whom they wait for, by secret
    private final Set<Wire> wires = ConcurrentHashMap.newKeySet();
    private Net net;
    private long idleSince;

    Circles(Post post, User user, NetSource source, Logger log, ScheduledExecutorService worker) {
        this.post = post;
        this.user = user;
        this.source = source;
        this.log = log;
        this.worker = worker;
        worker.scheduleWithFixedDelay(() -> safely(this::look), 1, 1, TimeUnit.SECONDS);
    }

    private void safely(Runnable what) {
        try {
            what.run();
        } catch (RuntimeException e) {
            log.warn("Direct connections: {}", e.toString());
        }
    }

    private void later(Runnable what) {
        try {
            worker.execute(() -> safely(what));
        } catch (RejectedExecutionException e) {
            // the module is off
        }
    }

    // ---- for other modules

    void register(String kind, Kind what) {
        later(() -> kinds.put(kind, what));
    }

    void unregister(String kind) {
        later(() -> {
            offers.stream().filter(o -> o.key.kind.equals(kind)).toList().forEach(this::forget); // closes the questions
            kinds.remove(kind);
            rings.values().stream().filter(r -> r.key.kind.equals(kind)).toList().forEach(this::end);
        });
    }

    /** The circle of this kind in the user's channel, new or as it is. */
    Circle circle(String kind, long server, long channel) {
        try {
            return worker.submit(() -> {
                Key key = new Key(kind, server, channel);
                boolean fresh = !rings.containsKey(key);
                Ring r = rings.computeIfAbsent(key, Ring::new);
                if (fresh && post.channel(server) == channel) {
                    tell(r, "who|" + kind + "|" + channel);
                }
                return r;
            }).get();
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- one person, wherever they are on the server

    void expect(String kind, String id, Person who, Consumer<Line> handler) {
        later(() -> doors.put(new Door(kind, id, who), handler));
    }

    void refuse(String kind, String id, Person who) {
        later(() -> doors.remove(new Door(kind, id, who)));
    }

    /** Tells this person how to reach the user, who has agreed to that. */
    void connect(String kind, String id, Person who, Consumer<Line> handler) {
        later(() -> {
            if (user.blocks(who)) {
                return;
            }
            String secret = secret();
            calls.put(secret, new Call(who, handler, System.nanoTime() + TimeUnit.SECONDS.toNanos(60)));
            address(ticket -> post.toPerson(who, "line|" + kind + "|" + id + "|" + secret + "|" + ticket));
        });
    }

    private void called(Person from, String[] p) {
        Consumer<Line> handler = p.length == 5 && !user.blocks(from) ? doors.get(new Door(p[1], p[2], from)) : null;
        if (handler == null) {
            log.debug("Nobody waits for a connection with {}", from.name());
            return;
        }
        reach(from, p[3], p[4], pipe -> hand(from, pipe, handler));
    }

    private void hand(Person who, Net.Pipe pipe, Consumer<Line> handler) {
        Wire wire = new Wire(who, pipe);
        wires.add(wire);
        log.info("Connected directly with {}", who.name());
        Net.daemon("direct-line", () -> handler.accept(wire));
    }

    private final class Wire implements Line {
        private final Person who;
        private final Net.Pipe pipe;

        Wire(Person who, Net.Pipe pipe) {
            this.who = who;
            this.pipe = pipe;
        }

        @Override
        public Person person() {
            return who;
        }

        @Override
        public void write(byte[] message) throws IOException {
            pipe.write(message);
        }

        @Override
        public byte[] read() throws IOException {
            return pipe.read(Circle.MAX_BYTES);
        }

        @Override
        public void send(byte[] small) throws IOException {
            pipe.send(small);
        }

        @Override
        public byte[] receive() throws IOException {
            return pipe.receive();
        }

        @Override
        public void close() {
            wires.remove(this);
            pipe.close();
        }
    }

    private boolean may(Ring ring, Person who) {
        return !user.blocks(who) && !ring.hidden.test(who);
    }

    /** To everybody in the channel who may know about it. */
    private void tell(Ring ring, String text) {
        List<Person> here = post.here(ring.key.server);
        if (here.stream().allMatch(p -> may(ring, p))) {
            post.toChannel(ring.key.server, text);
        } else {
            here.stream().filter(p -> may(ring, p)).forEach(p -> post.toPerson(p, text));
        }
    }

    // ---- what arrives through TeamSpeak

    void received(Person from, String text) {
        later(() -> {
            String[] p = text.split("\\|", 5);
            if (p[0].equals("line")) {
                called(from, p);
                return;
            }
            if (p.length < 3 || !p[2].matches("\\d{1,18}")) {
                return;
            }
            Key key = new Key(p[1], from.server(), Long.parseLong(p[2]));
            if (!kinds.containsKey(key.kind) || post.channel(from.server()) != key.channel || !post.here(from.server()).contains(from) || user.blocks(from)) {
                return;
            }
            Ring ring = rings.get(key);
            log.debug("Message '{}' for {} from {}", p[0].replaceAll("[^a-z]", "?"), key.kind, from.name()); // never the rest: it holds addresses
            switch (p[0]) {
                case "offer" -> {
                    if (offers.size() < 200) {
                        offers.add(new Offer(key, from));
                        consider(new Offer(key, from));
                    }
                }
                case "stop" -> forget(new Offer(key, from));
                case "who" -> {
                    if (ring != null && ring.offering && !ring.links.containsKey(from) && may(ring, from)) {
                        post.toPerson(from, "offer|" + key.kind + "|" + key.channel);
                    }
                }
                case "yes" -> {
                    if (ring != null && ring.offering && p.length == 5 && may(ring, from)) {
                        dial(ring, from, p[3], p[4]);
                    }
                }
                default -> { }
            }
        });
    }

    private void forget(Offer offer) {
        offers.remove(offer);
        Kind kind = kinds.get(offer.key.kind);
        if (asking.remove(offer) && kind != null) {
            user.forget(offer.from, kind.what);
        }
    }

    /** Somebody offers something: accept, ask, or leave it. */
    private void consider(Offer offer) {
        Ring ring = rings.get(offer.key);
        if (ring != null && ring.links.containsKey(offer.from) || !kinds.containsKey(offer.key.kind)) {
            return;
        }
        if (ring != null && ring.offering && may(ring, offer.from)) { // both agreed already; one of them has to begin
            if (post.me(offer.key.server) < offer.from.id()) {
                accept(offer);
            }
            return;
        }
        if (user.trusts(offer.from)) {
            accept(offer);
        } else if (!declined.contains(offer) && asking.add(offer)) {
            log.info("Asking whether to trust {} for {}", offer.from.name(), offer.key.kind);
            user.trust(offer.from, kinds.get(offer.key.kind).what, yes -> later(() -> {
                if (!asking.remove(offer)) {
                    return; // too late
                }
                log.info("{} is {}", offer.from.name(), yes ? "trusted" : "not trusted");
                if (yes) {
                    accept(offer);
                } else {
                    declined.add(offer);
                }
            }));
        }
    }

    private void accept(Offer offer) {
        Kind kind = kinds.get(offer.key.kind);
        if (kind == null || !offers.contains(offer) || post.channel(offer.key.server) != offer.key.channel) {
            return;
        }
        declined.remove(offer);
        Ring ring = rings.computeIfAbsent(offer.key, Ring::new);
        kind.accepted.accept(ring);
        String secret = secret();
        expected.put(secret, new Expected(offer.key, offer.from, System.nanoTime() + TimeUnit.SECONDS.toNanos(60)));
        address(ticket -> post.toPerson(offer.from, "yes|" + offer.key.kind + "|" + offer.key.channel + "|" + secret + "|" + ticket));
    }

    private String secret() {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private void address(Consumer<String> then) {
        try {
            Net n = net();
            Net.daemon("direct-address", () -> {
                try {
                    String ticket = n.ticket();
                    later(() -> then.accept(ticket));
                } catch (IOException e) {
                    log.warn("No address for direct connections: {}", e.getMessage());
                }
            });
        } catch (IOException | LinkageError e) {
            log.error("Direct connections do not work here", e);
        }
    }

    private Net net() throws IOException {
        idleSince = System.nanoTime();
        if (net == null) {
            long start = System.nanoTime();
            net = source.open();
            net.accept(this::incoming);
            log.info("Direct connections ready in {} ms", (System.nanoTime() - start) / 1_000_000);
        }
        return net;
    }

    // ---- connections

    private void dial(Ring ring, Person to, String secret, String ticket) {
        reach(to, secret, ticket, pipe -> join(ring, to, pipe));
    }

    private void reach(Person to, String secret, String ticket, Consumer<Net.Pipe> then) {
        try {
            Net n = net();
            Net.daemon("direct-dial", () -> {
                long start = System.nanoTime();
                try {
                    Net.Pipe pipe = n.dial(ticket);
                    log.debug("Reached {} after {} ms", to.name(), (System.nanoTime() - start) / 1_000_000);
                    pipe.write(secret.getBytes(StandardCharsets.US_ASCII));
                    later(() -> then.accept(pipe));
                } catch (IOException e) {
                    log.warn("Could not reach {}: {}", to.name(), e.getMessage());
                }
            });
        } catch (IOException | LinkageError e) {
            log.error("Direct connections do not work here", e);
        }
    }

    private void incoming(Net.Pipe pipe) {
        try {
            String secret = new String(pipe.read(64), StandardCharsets.US_ASCII);
            later(() -> {
                Call call = calls.remove(secret);
                if (call != null && call.until >= System.nanoTime() && !user.blocks(call.who)) {
                    hand(call.who, pipe, call.handler);
                    return;
                }
                Expected e = expected.remove(secret);
                Ring ring = e == null || e.until < System.nanoTime() ? null : rings.get(e.key);
                if (ring == null) {
                    log.warn("Refused a direct connection that nobody expected");
                    pipe.close();
                } else {
                    join(ring, e.who, pipe);
                }
            });
        } catch (IOException e) {
            pipe.close();
        }
    }

    private void join(Ring ring, Person who, Net.Pipe pipe) {
        if (rings.get(ring.key) != ring || post.channel(ring.key.server) != ring.key.channel || !post.here(ring.key.server).contains(who) || user.blocks(who)) {
            pipe.close();
            return;
        }
        Link old = ring.links.put(who, new Link(ring, who, pipe));
        if (old != null) {
            old.pipe.close();
        }
        log.info("Connected directly with {} for {}", who.name(), ring.key.kind);
        ring.links.get(who).start();
        ring.deliver(() -> ring.join.accept(who));
        ring.changed();
    }

    private void gone(Link link) {
        link.pipe.close();
        if (link.ring.links.remove(link.who, link)) {
            log.info("Direct connection with {} ended", link.who.name());
            link.ring.changed();
        }
    }

    private void end(Ring ring) {
        rings.remove(ring.key);
        ring.stop();
    }

    /** Once a second: who came, who left, what is not needed any more. */
    private void look() {
        for (Ring r : List.copyOf(rings.values())) {
            boolean there = post.channel(r.key.server) == r.key.channel;
            List<Person> here = there ? post.here(r.key.server) : List.of();
            if (!there && (r.offering || !r.links.isEmpty())) {
                r.stop();
            }
            for (Link l : List.copyOf(r.links.values())) {
                if (!here.contains(l.who) || user.blocks(l.who)) {
                    gone(l);
                }
            }
            if (r.offering) {
                r.offered.retainAll(here);
                for (Person p : here) {
                    boolean may = may(r, p);
                    if (may ? r.offered.add(p) : r.offered.remove(p)) {
                        post.toPerson(p, (may ? "offer|" : "stop|") + r.key.kind + "|" + r.key.channel);
                    }
                }
            }
        }
        for (Offer o : List.copyOf(offers)) {
            if (post.channel(o.key.server) != o.key.channel || !post.here(o.key.server).contains(o.from) || user.blocks(o.from)) {
                forget(o);
            }
        }
        long now = System.nanoTime();
        expected.values().removeIf(e -> e.until < now);
        calls.values().removeIf(c -> c.until < now);
        if (!expected.isEmpty() || !calls.isEmpty() || !wires.isEmpty() || rings.values().stream().anyMatch(r -> !r.links.isEmpty())) {
            idleSince = now;
        } else if (net != null && now - idleSince > REST) {
            Net old = net;
            net = null;
            log.debug("Direct connections put away, nobody needs them");
            Net.daemon("direct-close", old::close);
        }
    }

    void close() {
        try {
            worker.submit(() -> safely(() -> List.copyOf(rings.values()).forEach(this::end))).get(3, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.debug("Direct connections did not end in time: {}", e.toString());
        }
        worker.shutdownNow();
        wires.forEach(Wire::close);
        if (net != null) {
            net.close();
        }
    }

    /** One connection of a ring. */
    private final class Link {
        final Ring ring;
        final Person who;
        final Net.Pipe pipe;
        final LinkedBlockingQueue<byte[]> out = new LinkedBlockingQueue<>();
        final AtomicLong waiting = new AtomicLong();

        Link(Ring ring, Person who, Net.Pipe pipe) {
            this.ring = ring;
            this.who = who;
            this.pipe = pipe;
        }

        void send(byte[] data) {
            if (waiting.addAndGet(data.length) > MOST_WAITING) {
                log.warn("The connection with {} is too slow", who.name());
                later(() -> gone(this));
            } else {
                out.add(data);
            }
        }

        void start() {
            Net.daemon("direct-write", () -> {
                try {
                    while (ring.links.get(who) == this) {
                        byte[] next = out.poll(1, TimeUnit.SECONDS);
                        if (next != null) {
                            pipe.write(next);
                            waiting.addAndGet(-next.length);
                        }
                    }
                } catch (IOException | InterruptedException e) {
                    later(() -> gone(this));
                }
            });
            Net.daemon("direct-read", () -> {
                try {
                    while (true) {
                        byte[] data = pipe.read(Circle.MAX_BYTES);
                        // waits until it was handled, so that nobody can fill the memory
                        worker.submit(() -> safely(() -> {
                            if (ring.links.get(who) == this) {
                                ring.deliver(() -> ring.data.accept(who, data));
                            }
                        })).get();
                    }
                } catch (IOException | InterruptedException | ExecutionException | RejectedExecutionException e) {
                    later(() -> gone(this));
                }
            });
        }
    }

    private final class Ring implements Circle {
        final Key key;
        final Map<Person, Link> links = new java.util.concurrent.ConcurrentHashMap<>();
        final Set<Person> offered = new HashSet<>();
        final List<Runnable> change = new CopyOnWriteArrayList<>();
        volatile boolean offering;
        volatile Predicate<Person> hidden = p -> false;
        BiConsumer<Person, byte[]> data;
        Consumer<Person> join;
        List<Runnable> early = new ArrayList<>(); // until the module has set its handlers; then null

        Ring(Key key) {
            this.key = key;
        }

        void changed() {
            change.forEach(Runnable::run);
        }

        /** What comes before the handlers are set waits for them. */
        void deliver(Runnable what) {
            if (early == null) {
                what.run();
            } else if (early.size() < 100) {
                early.add(what);
            }
        }

        private void ready() {
            if (data != null && join != null && early != null) {
                List<Runnable> waiting = early;
                early = null;
                waiting.forEach(Circles.this::safely);
            }
        }

        void stop() {
            if (offering && post.channel(key.server) == key.channel) {
                tell(this, "stop|" + key.kind + "|" + key.channel);
            }
            offering = false;
            offered.clear();
            List<Link> all = new ArrayList<>(links.values());
            links.clear();
            all.forEach(l -> l.pipe.close());
            changed();
        }

        @Override
        public long server() {
            return key.server;
        }

        @Override
        public long channel() {
            return key.channel;
        }

        @Override
        public void offer() {
            later(() -> {
                if (!offering && post.channel(key.server) == key.channel && kinds.containsKey(key.kind)) {
                    user.share(kinds.get(key.kind).what, yes -> later(() -> {
                        if (yes && !offering && rings.get(key) == this && post.channel(key.server) == key.channel) {
                            offering = true;
                            post.here(key.server).stream().filter(p -> may(this, p)).forEach(offered::add);
                            tell(this, "offer|" + key.kind + "|" + key.channel);
                            offers.stream().filter(o -> o.key.equals(key)).toList().forEach(o -> {
                                if (asking.remove(o)) {
                                    user.forget(o.from, kinds.get(key.kind).what);
                                }
                                consider(o);
                            });
                            changed();
                        }
                    }));
                }
            });
        }

        @Override
        public Circle hideFrom(Predicate<Person> people) {
            hidden = people;
            return this;
        }

        @Override
        public boolean isOffering() {
            return offering;
        }

        @Override
        public void withdraw() {
            later(() -> {
                if (offering) {
                    offering = false;
                    offered.clear();
                    if (post.channel(key.server) == key.channel) {
                        tell(this, "stop|" + key.kind + "|" + key.channel);
                    }
                    changed();
                }
            });
        }

        @Override
        public long waiting(Person to) {
            Link l = links.get(to);
            return l == null ? 0 : l.waiting.get();
        }

        @Override
        public void ask() {
            later(() -> offers.stream().filter(o -> o.key.equals(key)).toList().forEach(o -> {
                declined.remove(o);
                consider(o);
            }));
        }

        @Override
        public List<Person> people() {
            return List.copyOf(links.keySet());
        }

        @Override
        public void send(byte[] message) {
            links.values().forEach(l -> l.send(message));
        }

        @Override
        public void send(Person to, byte[] message) {
            Link l = links.get(to);
            if (l != null) {
                l.send(message);
            }
        }

        @Override
        public Circle onData(BiConsumer<Person, byte[]> handler) {
            later(() -> {
                data = handler;
                ready();
            });
            return this;
        }

        @Override
        public Circle onJoin(Consumer<Person> handler) {
            later(() -> {
                join = handler;
                ready();
            });
            return this;
        }

        @Override
        public Circle onChange(Runnable handler) {
            change.clear();
            change.add(handler);
            return this;
        }

        @Override
        public void close() {
            later(() -> end(this));
        }
    }
}
