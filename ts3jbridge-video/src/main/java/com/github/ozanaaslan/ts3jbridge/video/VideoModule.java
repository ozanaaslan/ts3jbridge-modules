package com.github.ozanaaslan.ts3jbridge.video;

import com.github.ozanaaslan.ts3jbridge.api.client.Audience;
import com.github.ozanaaslan.ts3jbridge.api.client.Client;
import com.github.ozanaaslan.ts3jbridge.api.client.Contacts;
import com.github.ozanaaslan.ts3jbridge.api.client.Server;
import com.github.ozanaaslan.ts3jbridge.api.module.Module;
import com.github.ozanaaslan.ts3jbridge.api.settings.Setting;
import com.github.ozanaaslan.ts3jbridge.api.ui.Badge;
import com.github.ozanaaslan.ts3jbridge.api.ui.DockArea;
import com.github.ozanaaslan.ts3jbridge.api.ui.Panel;
import com.github.ozanaaslan.ts3jbridge.api.widget.Element;
import com.github.ozanaaslan.ts3jbridge.api.widget.Widget;
import com.github.ozanaaslan.ts3jbridge.direct.Circle;
import com.github.ozanaaslan.ts3jbridge.direct.DirectModule;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.awt.geom.Point2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** Screen, window or camera for the people in the channel. */
public final class VideoModule extends Module implements Picker.Control {

    private static final String KIND = "video";
    private static final String PASSED = "videorelay";
    private static final int KEPT = 60; // seconds that the smaller picture is still made when nobody needs it
    private static final int DIRECT = 2; // viewers that the user sends to, if others help

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "video");
        t.setDaemon(true);
        return t;
    });
    private final Map<Person, Viewer> viewers = new ConcurrentHashMap<>();
    private DirectModule direct;
    private volatile Picker picker;
    private Panel window; // Swing thread

    // only on the worker
    private Tools tools;
    private Exchange exchange;
    private volatile Exchange heard; // the same, for other threads
    private Circle circle;
    private volatile ShadowPlaces shadow; // null without that module
    private final java.util.Set<Person> announced = new java.util.HashSet<>(); // that they share, on a Shadow server
    private Sender sender;
    private Wish wish;
    private Cast cast; // what is shared, if it was picked in the dialog of a Wayland desktop
    private Cast next; // being picked, or picked and not shared yet
    private Wish current;
    private Map<Person, Fan.Flow> before = Map.of();
    private long beforeAt;
    private Audience audience;
    private String live;
    private Automatic automatic; // null: the quality is fixed
    private Weak weak = new Weak();
    private Quality smaller; // for people with slow connections; null: nobody needs it now
    private int unused; // seconds since somebody got it
    private Sender speaker; // records the sound, which goes on when the quality changes
    private volatile Hardware hardware;
    private CompletableFuture<Hardware> looking;
    private Relay relay;
    private final Object air = new Object();
    private Sender onAir; // whose pictures go out; guarded by air
    private final Map<Person, Watching> watching = new HashMap<>();
    private final Map<Person, BufferedImage> small = new ConcurrentHashMap<>();
    private final Map<Person, Long> arrived = new ConcurrentHashMap<>();
    private volatile Shown shown = new Shown(null, null, 0, false, List.of(), List.of());
    private volatile Stage stage; // all videos the user watches
    private volatile Panel dock;
    private boolean pointing; // viewers may point
    private Overlay overlay; // shows the user where; guarded by lamp
    private final Object lamp = new Object();
    private Widget widget;
    private Setting<Boolean> sounds;
    private Setting<Boolean> symbols;
    private Presence presence;
    private final Map<Tones, java.nio.file.Path> tones = new java.util.EnumMap<>(Tones.class);
    private final Map<Integer, Badge> badges = new HashMap<>(); // of the server below
    private final Map<Integer, String> drawn = new HashMap<>();
    private long badgesOn;
    private java.util.Set<Object> audienceBefore = java.util.Set.of(); // who watched what the user has to do with
    private java.util.Set<Object> videosBefore = java.util.Set.of();
    private long toneAt;

    /** What the widget shows. */
    private record Shown(String live, String viewers, int helped, boolean pointing, List<Stream> streams, List<Known> known) {}

    /** Somebody shares it, but there is no connection: not asked yet, or the answer was no. */
    private record Known(Person who, String kind) {}

    private record Stream(Person who, Exchange.Info info, boolean watched, String viewers) {}

    /** Chosen, but the user has not agreed to be seen yet. */
    private record Wish(Source source, Quality quality, boolean sound) {}

    private record Watching(Viewer viewer, Exchange.Info info) {}

    @Override
    public void onEnable() {
        direct = context().modules().instance("direct", DirectModule.class).orElseThrow();
        audience = new Audience(teamSpeak().contacts(), store());
        sounds = settings().check("sounds", "Play a sound when somebody begins or stops watching, and when a video ends", true)
                .help("For the videos you share and those you watch.");
        symbols = settings().check("symbols", "Show symbols behind the names of those who share a video or watch one", true);
        presence = new Presence(new Presence.World() {
            @Override
            public void toChannel(String text) {
                place().ifPresent(p -> p.toChannel(text));
            }

            @Override
            public void to(Person who, String text) {
                place().filter(p -> p.id() == who.server()).ifPresent(p -> p.to(who, text));
            }

            @Override
            public void changed() {
                showWidget();
            }
        });
        peers().onMessage((from, text) -> {
            Person who = DirectModule.person(from);
            later(() -> presence(who, text));
        });
        for (Tones t : Tones.values()) {
            try {
                tones.put(t, t.write(dataFolder().resolve("sounds")));
            } catch (IOException e) {
                logger().warn("No sound: {}", e.toString());
            }
        }
        if (context().modules().find("shadow").flatMap(com.github.ozanaaslan.ts3jbridge.api.module.ModuleInfo::instance).isPresent()) {
            shadow = new ShadowPlaces(this);
        }
        timers().every(1, () -> later(this::look));
        timers().every(5, () -> later(() -> {
            if (next != null && next.isForgotten(120)) { // the user did not share after all
                if (wish != null && next.is(wish.source)) {
                    wish = null;
                }
                dropNext();
            }
        }));
        hooks().clientMenu("Leave out of my video, or let in again", c -> {
            String uid = c.uniqueId();
            let(uid, audience.isLeftOut(uid));
            show(c.nickname().replace("[", "\\[") + (audience.isLeftOut(uid) ? " cannot watch your video any more." : " may watch your video again, unless blocked or not a friend."));
        });
        ui().addToolBarButton("Video", "Share your screen, a window or your camera", this::openPicker);
        hooks().hotkey("open", "Open the window for sharing video", this::openPicker);
        hooks().clientMenu("Watch video", c -> later(() -> watchAgain(c)));
        if (Tools.supported()) {
            direct.register(KIND, "a video", c -> later(() -> join(c)));
            direct.register(PASSED, "a video that they pass on", c -> later(() -> relay.accepted(c)));
            relay = new Relay(() -> direct.circle(PASSED, teamSpeak().servers().get(circle.server())), new Relay.Got() {
                @Override
                public void piece(Person from, Person by, byte[] piece) {
                    Exchange x = heard;
                    if (x != null) {
                        x.passed(from, by, piece);
                    }
                }

                @Override
                public void lost(Person from) {
                    Exchange x = heard;
                    if (x != null) {
                        x.relayLost(from);
                    }
                }
            });
            relay.help(helps());
            widget = widgets().add("videos", "Videos", server -> draw()).updateEvery(5);
        }
    }

    @Override
    public void onDisable() throws Exception {
        if (direct != null) {
            direct.unregister(KIND);
            direct.unregister(PASSED);
        }
        later(() -> {
            stopSending();
            dropNext();
            List.copyOf(watching.keySet()).forEach(this::close);
            if (relay != null) {
                relay.close();
            }
            badges(null, Map.of());
            if (shadow != null) {
                if (circle != null && shadowed(circle)) {
                    circle.close();
                }
                shadow.close();
            }
        });
        worker.shutdown();
        worker.awaitTermination(5, TimeUnit.SECONDS);
    }

    void later(Runnable what) {
        try {
            worker.execute(() -> {
                try {
                    what.run();
                } catch (RuntimeException e) {
                    logger().error("Video", e);
                }
            });
        } catch (RejectedExecutionException e) {
            // the module is off
        }
    }

    private Tools tools() throws IOException {
        if (tools == null) {
            long start = System.nanoTime();
            tools = Tools.unpack(dataFolder().resolve("bin"));
            logger().info("FFmpeg ready in {} ms", (System.nanoTime() - start) / 1_000_000);
        }
        return tools;
    }

    // ---- what this computer can do

    /** Tries it once, and remembers it for a week. */
    private synchronized CompletableFuture<Hardware> hardware() {
        if (looking == null || looking.isCompletedExceptionally()) {
            CompletableFuture<Hardware> found = new CompletableFuture<>();
            looking = found;
            Sender.thread("video-hardware", () -> {
                try {
                    Tools t = CompletableFuture.supplyAsync(() -> {
                        try {
                            return tools();
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }, worker).join();
                    Hardware h = Hardware.read(store().get("hardware", ""), System.currentTimeMillis());
                    if (h == null) {
                        h = Hardware.look(t, logger());
                        store().set("hardware", h.save(System.currentTimeMillis()));
                    }
                    hardware = h;
                    found.complete(h);
                } catch (RuntimeException e) {
                    logger().warn("Could not check what this computer can do: {}", e.toString());
                    found.completeExceptionally(e);
                }
            });
        }
        return looking;
    }

    /** What worked before does not any more, for example after a new driver. */
    private synchronized void lookAgain() {
        store().remove("hardware");
        looking = null;
        hardware = null;
    }

    // ---- the widget

    private boolean helps() {
        return store().get("help", false);
    }

    private void help(boolean on) {
        store().set("help", on);
        logger().info("Passing videos on is {}", on ? "on" : "off");
        later(() -> {
            relay.help(on);
            if (exchange != null) {
                exchange.relays(on && !shadowed(circle));
            }
        });
    }

    private Element draw() {
        Shown s = shown;
        List<Element> all = new ArrayList<>();
        if (s.live != null) {
            all.add(Element.bold(s.live));
            all.add(Element.small(s.viewers));
            all.add(Element.check("Viewers may point with their mouse", s.pointing, this::pointing));
            all.add(Element.button("Stop sharing", this::stop));
        }
        List<Stream> more = s.streams.stream().filter(v -> !v.watched).toList();
        boolean many = s.streams.size() > 1;
        if (many) {
            if (!all.isEmpty()) {
                all.add(Element.line());
            }
            all.add(Element.bold(s.streams.size() + " videos in this channel"));
            if (more.size() > 1) {
                all.add(Element.button("Watch all", () -> later(() -> more.forEach(v -> open(v.who, v.info)))));
            }
        }
        for (Stream v : s.streams) {
            if (!all.isEmpty()) {
                all.add(Element.line());
            }
            all.add(Element.bold(name(v.who) + " shares " + what(v.info.kind())));
            BufferedImage picture = small.get(v.who);
            if (many && !v.watched && picture != null) { // small ones, so that they all fit
                all.add(Element.row(Element.picture(picture, 63), Element.button("Watch", () -> later(() -> open(v.who, v.info)))));
            } else if (v.watched) {
                all.add(Element.small(v.viewers));
                all.add(Element.button("Leave", () -> later(() -> leave(v.who))));
            } else {
                if (picture != null) {
                    all.add(Element.picture(picture, 126));
                }
                if (!v.viewers.isEmpty()) {
                    all.add(Element.small(v.viewers));
                }
                all.add(Element.button("Watch", () -> later(() -> open(v.who, v.info))));
            }
        }
        for (Known k : s.known) {
            if (!all.isEmpty()) {
                all.add(Element.line());
            }
            all.add(Element.bold(name(k.who) + " shares " + what(k.kind)));
            all.add(Element.button("Connect to watch", () -> later(() -> ask(k.who))));
        }
        if (s.streams.stream().anyMatch(v -> v.watched && v.who.server() > 0)) { // a Shadow server does that itself
            all.add(Element.check("Pass it on to other viewers", helps(), this::help));
            all.add(Element.small(s.helped > 0 ? "You pass it on to " + s.helped + "." : "Saves their upload. Others could see your IP address."));
        }
        if (all.isEmpty()) {
            all.add(Element.small("Nobody shares a video here."));
            all.add(Element.button("Share video", this::openPicker));
        }
        return Element.column(all.toArray(Element[]::new));
    }

    private String alsoWatch(Person who) {
        Presence.Status st = presence.streams().get(who);
        if (st == null || st.viewers().isEmpty()) {
            return "";
        }
        Place p = place().filter(x -> x.id() == who.server()).orElse(null);
        List<String> names = p == null ? new ArrayList<>() : new ArrayList<>(p.others().stream().filter(c -> st.viewers().contains(c.id())).map(VideoModule::name).sorted().toList());
        if (p != null && st.viewers().contains(p.me())) {
            names.add("you");
        }
        return names.isEmpty() ? "" : "Watching: " + String.join(", ", names);
    }

    /** Only on the worker. */
    private void showWidget() {
        List<Stream> streams = exchange == null ? List.of() : exchange.sharing().entrySet().stream().map(e -> new Stream(e.getKey(), e.getValue(), watching.containsKey(e.getKey()), alsoWatch(e.getKey())))
                .sorted(java.util.Comparator.comparing((Stream v) -> v.who.name()).thenComparing(v -> v.who.id())).toList();
        small.keySet().retainAll(streams.stream().map(Stream::who).toList());
        Shown now = new Shown(live, viewersText(), relay == null ? 0 : relay.helped(), pointing, streams,
                presence.streams().entrySet().stream().filter(e -> streams.stream().noneMatch(v -> v.who.equals(e.getKey()))).map(e -> new Known(e.getKey(), e.getValue().kind()))
                        .sorted(java.util.Comparator.comparing(k -> k.who.name())).toList());
        if (!now.equals(shown)) {
            shown = now;
            if (widget != null) {
                widget.update();
            }
        }
    }

    // ---- the window for sharing

    void openPicker() {
        if (!Tools.supported()) {
            show("Video only works on Windows and Linux so far.");
            return;
        }
        Picker.onSwing(() -> {
            if (window != null) {
                window.remove();
            }
            window = ui().window("Share video", 600, 600, () -> {
                Picker p = new Picker(this, quality());
                picker = p;
                p.refresh();
                later(this::showState);
                hardware().thenAccept(h -> {
                    java.util.Set<Compression> can = java.util.EnumSet.noneOf(Compression.class);
                    for (Compression c : Compression.values()) {
                        if (h.can(c)) {
                            can.add(c);
                        }
                    }
                    Picker.onSwing(() -> p.hardware(can, h.summary()));
                });
                return p;
            });
            window.show();
        });
    }

    private Quality quality() {
        return Quality.read(store().get("quality", ""));
    }

    // ---- who may watch

    private boolean mayWatch(Person p) {
        return audience.allows(uid(p)) && (p.server() > 0 || !audience.isLeftOut(p.clientUid()));
    }

    /** As in the contacts. On a Shadow server that is only known of those who have shown it; the others have a number of that server. */
    private String uid(Person p) {
        ShadowPlaces s = shadow;
        return p.server() > 0 || s == null ? p.clientUid() : s.teamSpeak(p.uid()).orElse(p.uid());
    }

    @Override
    public void pointing(boolean on) {
        later(() -> {
            pointing = on;
            if (exchange != null && sender != null) {
                logger().info("Viewers may {}point", on ? "" : "not ");
                exchange.pointing(on);
                overlay(on);
            }
            Picker p = picker;
            if (p != null) {
                Picker.onSwing(() -> p.pointing(on));
            }
            showWidget();
        });
    }

    private void overlay(boolean on) {
        synchronized (lamp) {
            if (overlay != null) {
                overlay.close();
                overlay = null;
            }
            Exchange x = exchange;
            if (x != null) {
                x.drawn(false);
            }
            if (on && current != null && Overlay.supports(current.source)) {
                boolean picked = current.source.id().startsWith(Cast.ASK);
                try {
                    Overlay[] made = new Overlay[1];
                    overlay = made[0] = new Overlay(tools(), current.source, cast == null ? null : cast.place(), logger(), new Overlay.Listener() {
                        @Override
                        public void works(boolean recorded) {
                            later(() -> {
                                if (overlay == made[0] && x != null) {
                                    x.drawn(recorded);
                                }
                            });
                        }

                        @Override
                        public void failed() {
                            later(() -> {
                                if (overlay == made[0]) {
                                    if (x != null) {
                                        x.drawn(false);
                                    }
                                    say(picked && current != null && current.source.kind() == Source.Kind.WINDOW
                                            ? "Your desktop does not tell where the window is, so you cannot see where viewers point. Share the whole screen for that."
                                            : "You cannot see on your screen where viewers point. The viewers can.");
                                }
                            });
                        }
                    });
                } catch (IOException e) {
                    logger().warn("You cannot see where viewers point: {}", e.getMessage());
                }
            }
        }
    }

    @Override
    public void onlyFriends(boolean only) {
        audience.setOnlyFriends(only);
        later(this::look);
    }

    @Override
    public void let(String uid, boolean watch) {
        audience.leaveOut(uid, !watch);
        if (watch && shadow != null) {
            shadow.teamSpeak(uid).ifPresent(u -> audience.leaveOut(u, false));
        }
        logger().info("Somebody {} the user's video", watch ? "may watch" : "is left out of");
        later(this::look);
    }

    /** The server whose channel counts: the one of the video, or else the one in front. */
    private java.util.Optional<Place> place() {
        if (circle == null || shadowed(circle) && !busy() && exchange.sharing().isEmpty()) {
            return front();
        }
        return shadowed(circle) ? shadowPlace() : java.util.Optional.of(teamSpeak().servers().get(circle.server())).filter(Server::isConnected).map(OnTeamSpeak::new);
    }

    /** The server whose tab the user looks at. */
    private java.util.Optional<Place> front() {
        java.util.Optional<Place> there = shadowPlace();
        if (there.isPresent() && shadow.inFront()) {
            return there;
        }
        java.util.Optional<Place> usual = teamSpeak().servers().current().filter(Server::isConnected).map(OnTeamSpeak::new);
        return usual.isPresent() ? usual : there;
    }

    private java.util.Optional<Place> shadowPlace() {
        return shadow == null ? java.util.Optional.empty() : shadow.now();
    }

    /** On a Shadow server or in a call: there it is not offered, whoever has the module just takes part. */
    private static boolean shadowed(Circle c) {
        return c.server() < 0;
    }

    /** Whether a video runs in the circle of now. On the worker. */
    boolean isBusy() {
        return circle != null && shadowed(circle) && busy();
    }

    private boolean busy() {
        return sender != null || wish != null || !watching.isEmpty();
    }

    /** While there is nothing else, the user takes part on the Shadow server, to see who shares there. */
    void settle() {
        if (!Tools.supported()) {
            return;
        }
        Place p = shadowPlace().orElse(null);
        if (circle != null && shadowed(circle) && (p == null || p.circle(KIND) != circle)) {
            end();
        }
        if (circle == null && p != null) {
            join(p.circle(KIND));
        }
    }

    void presence(Person who, String text) {
        if (audience.relation(uid(who)) != Contacts.Relation.BLOCKED && place().filter(s -> s.id() == who.server()).isPresent()) {
            presence.received(who, text);
        }
    }

    /** An entry for the right click on somebody. */
    record Entry(String text, boolean checked, Runnable action) {}

    /** On a Shadow server; on any thread. */
    List<Entry> menu(int id, String member, boolean me, boolean mayShare) {
        Shown s = shown;
        List<Entry> all = new ArrayList<>();
        if (me && s.live != null) {
            all.add(new Entry("Stop Sharing Video", false, this::stop));
        } else if (me && mayShare) {
            all.add(new Entry("Share Video...", false, this::openPicker));
        } else if (!me) {
            s.streams.stream().filter(v -> v.who.server() < 0 && v.who.id() == id).findFirst()
                    .ifPresent(v -> all.add(v.watched ? new Entry("Stop Watching Video", false, () -> later(() -> leave(v.who))) : new Entry("Watch Video", false, () -> later(() -> open(v.who, v.info)))));
            if (s.live != null) {
                boolean out = audience.isLeftOut(member);
                all.add(new Entry("Leave Out of My Video", out, () -> let(member, out)));
            }
        }
        return all;
    }

    /** As it always was: everybody is connected directly. */
    private final class OnTeamSpeak implements Place {
        private final Server server;

        OnTeamSpeak(Server server) {
            this.server = server;
        }

        @Override
        public long id() {
            return server.id();
        }

        @Override
        public long channel() {
            return server.currentChannel().id();
        }

        @Override
        public int me() {
            return server.self().id();
        }

        @Override
        public List<Person> others() {
            return server.currentChannel().clients().stream().filter(c -> !c.isSelf()).map(DirectModule::person).toList();
        }

        @Override
        public Circle circle(String kind) {
            return direct.circle(kind, server);
        }

        @Override
        public void toChannel(String text) {
            peers().sendToChannel(server, text).onError(e -> logger().debug("Could not ask the channel: {}", e.getMessage()));
        }

        @Override
        public void to(Person who, String text) {
            peers().sendTo(server.client(who.id()), text).onError(e -> logger().debug("Could not tell {}: {}", who.name(), e.getMessage()));
        }

        @Override
        public Badge badge(int id) {
            return ui().badge(server.client(id));
        }

        @Override
        public void play(Tones tone) {
            if (tones.containsKey(tone)) {
                teamSpeak().sdk().playWaveFile(server.id(), tones.get(tone).toString());
            }
        }

        @Override
        public int most() {
            return Integer.MAX_VALUE;
        }

        @Override
        public void say(String text) {
            show(text);
        }
    }

    private void say(String text) {
        place().or(this::front).ifPresentOrElse(p -> p.say(text), () -> show(text));
    }

    /** Tells the others what the user shares and who watches, and shows the same of them. */
    private void signs() {
        Place s = place().orElse(null);
        if (s == null) {
            presence.clear();
            audienceBefore = java.util.Set.of();
            videosBefore = java.util.Set.of();
            badges(null, Map.of());
            return;
        }
        List<Person> here = s.others();
        Presence.Status own = sender == null || current == null || exchange == null ? null
                : new Presence.Status(current.source.kind().name(), exchange.viewers().stream().map(Person::id).collect(Collectors.toSet()));
        presence.look(List.of(s.id(), s.channel()), here, here.stream().filter(this::mayWatch).toList(), own);

        int me = s.me();
        java.util.Set<Integer> there = here.stream().map(Person::id).collect(Collectors.toSet());
        there.add(me);
        Map<Integer, Presence.Status> all = new HashMap<>();
        presence.streams().forEach((who, status) -> all.put(who.id(), status));
        if (own != null) {
            all.put(me, own);
        }
        watching.keySet().forEach(who -> all.computeIfPresent(who.id(), (id, st) -> with(st, me))); // the user knows it first
        tones(me, own != null, all);

        java.util.Set<Integer> watch = all.values().stream().flatMap(st -> st.viewers().stream()).filter(there::contains).collect(Collectors.toSet());
        Map<Integer, String> signs = new HashMap<>();
        for (int id : there) {
            Presence.Status st = all.get(id);
            if (st != null || watch.contains(id)) {
                signs.put(id, (st == null ? "" : st.kind()) + "|" + (st == null ? 0 : st.viewers().stream().filter(there::contains).count()) + "|" + watch.contains(id));
            }
        }
        badges(s, symbols.get() ? signs : Map.of());
    }

    private static Presence.Status with(Presence.Status st, int viewer) {
        java.util.Set<Integer> more = new java.util.TreeSet<>(st.viewers());
        more.add(viewer);
        return new Presence.Status(st.kind(), more);
    }

    /** For the videos that the user shares or watches. */
    private void tones(int me, boolean shares, Map<Integer, Presence.Status> all) {
        java.util.Set<Object> videos = watching.keySet().stream().map(Person::id).collect(Collectors.toSet());
        if (shares) {
            videos.add(me);
        }
        java.util.Set<Object> now = new java.util.HashSet<>();
        videos.forEach(v -> {
            Presence.Status st = all.get(v);
            if (st != null) {
                st.viewers().forEach(who -> now.add(List.of(v, who)));
            }
        });
        Tones t = Tones.pick(videosBefore, videos, audienceBefore, now, all.keySet());
        videosBefore = videos;
        audienceBefore = now;
        long time = System.nanoTime();
        if (t != null && sounds.get() && time - toneAt > 300_000_000L) {
            toneAt = time;
            place().ifPresent(s -> s.play(t));
        }
    }

    private void badges(Place place, Map<Integer, String> signs) {
        long server = place == null ? 0 : place.id();
        if (server != badgesOn) {
            badges.values().forEach(Badge::remove);
            badges.clear();
            drawn.clear();
            badgesOn = server;
        }
        badges.entrySet().removeIf(b -> {
            if (!signs.containsKey(b.getKey())) {
                b.getValue().remove();
                drawn.remove(b.getKey());
                return true;
            }
            return false;
        });
        signs.forEach((id, sign) -> {
            if (!sign.equals(drawn.put(id, sign))) {
                String[] p = sign.split("\\|");
                badges.computeIfAbsent(id, place::badge)
                        .show(Signs.draw(p[0].isEmpty() ? null : p[0], Integer.parseInt(p[1]), Boolean.parseBoolean(p[2])));
            }
        });
    }

    /** Once a second. */
    private void look() {
        try {
            settle();
            signs();
        } catch (RuntimeException e) {
            logger().debug("Not connected any more: {}", e.toString());
        }
        if (exchange != null) {
            exchange.check();
            if (sender != null) {
                if (sender.isStill()) {
                    exchange.still();
                }
                followConnections();
            }
            long now = System.nanoTime();
            if (arrived.values().stream().anyMatch(at -> now - at > 1_500_000_000L)) {
                relay.still();
            }
        }
        showWidget();
        Picker p = picker;
        if (p == null || !p.isShowing()) {
            before = Map.of();
            return;
        }
        List<PeoplePanel.Row> rows = new ArrayList<>();
        Place place = front().orElse(null);
        List<Person> watch = exchange == null ? List.of() : exchange.viewers();
        List<Person> small = exchange == null ? List.of() : exchange.flows().stream().filter(Fan.Flow::small).map(Fan.Flow::who).toList();
        if (place != null) {
            for (Person who : place.others()) {
                Contacts.Relation r = audience.relation(uid(who));
                boolean friend = r == Contacts.Relation.FRIEND;
                boolean fixed = r == Contacts.Relation.BLOCKED || audience.isOnlyFriends() && !friend;
                String note = r == Contacts.Relation.BLOCKED ? "blocked" : watch.contains(who) ? (friend ? "friend, watching" : "watching") + (small.contains(who) ? ", smaller picture" : "") : friend ? "friend" : "";
                rows.add(new PeoplePanel.Row(who.clientUid(), name(who), note, mayWatch(who), fixed));
            }
        }
        boolean friends = audience.isOnlyFriends();
        String flow = flow();
        int most = place == null ? Integer.MAX_VALUE : place.most();
        Picker.onSwing(() -> {
            p.people(friends, rows);
            p.most(most);
            p.flow(flow);
        });
    }

    /** What really goes out. */
    private String flow() {
        long now = System.nanoTime();
        Map<Person, Fan.Flow> fresh = new HashMap<>();
        double all = 0;
        double[] once = new double[2]; // what goes over a server is sent once, for all with the same picture
        List<String> slow = new ArrayList<>();
        if (sender != null) {
            for (Fan.Flow f : exchange.flows()) {
                fresh.put(f.who(), f);
                Fan.Flow old = before.get(f.who());
                if (old != null && f.sent() >= old.sent()) {
                    double rate = (f.sent() - old.sent()) * 8 / ((now - beforeAt) / 1000.0);
                    all += rate;
                    once[f.small() ? 1 : 0] = Math.max(once[f.small() ? 1 : 0], rate);
                    if (f.left() > old.left()) {
                        slow.add(name(f.who()));
                    }
                }
            }
        }
        before = fresh;
        beforeAt = now;
        if (circle != null && circle.once()) {
            all = once[0] + once[1];
        }
        if (fresh.isEmpty()) {
            return " ";
        }
        if (sender.isStill() && slow.isEmpty()) {
            return "Nothing moves, so nothing is sent.";
        }
        int others = exchange.passedOn();
        long small = fresh.values().stream().filter(Fan.Flow::small).count();
        String more = (automatic == null ? "" : ", " + automatic.now().height() + "p " + automatic.now().rate() + " fps") + (others == 0 ? "" : ", " + others + " get it from other viewers")
                + (small == 0 ? "" : ", " + small + " with the smaller picture");
        return slow.isEmpty() ? String.format(java.util.Locale.ROOT, "Upload: %.1f Mbit/s", all) + more
                : "Too much for the connection with " + String.join(", ", slow) + (automatic == null ? ". Choose less." : ".");
    }

    @Override
    public void measure(Picker to) {
        Sender.thread("video-upload-check", () -> {
            double result = -1;
            try {
                result = Upload.measure();
                logger().info("Upload: {} Mbit/s", Math.round(result * 10) / 10.0);
            } catch (IOException e) {
                logger().warn("The upload could not be measured: {}", e.toString());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            double megabits = result;
            Picker.onSwing(() -> to.measured(megabits));
        });
    }

    @Override
    public void load(Picker to) {
        later(() -> {
            List<Source> all = null;
            try {
                all = new ArrayList<>(tools().screensAndWindows());
                all.addAll(tools().cameras());
            } catch (IOException e) {
                logger().error("Cannot list screens and windows", e);
            }
            List<Source> found = all;
            logger().debug("Found {} thing(s) to share", found == null ? 0 : found.size()); // titles of windows are private
            Picker.onSwing(() -> to.show(found));
        });
    }

    @Override
    public void share(Source source, Quality quality, boolean sound) {
        store().set("quality", quality.save());
        if (source.id().equals(Cast.ASK)) {
            later(() -> choose(quality, sound));
            return;
        }
        later(() -> {
            Place p = front().orElse(null);
            if (p == null) {
                show("Connect to a server first.");
                return;
            }
            if (p.most() <= 0) {
                p.say("You may not share a video on this server.");
                return;
            }
            if (circle == null || circle.server() != p.id() || circle.channel() != p.channel()) {
                join(p.circle(KIND));
            }
            wish = new Wish(source, fit(quality, p), sound);
            if (circle.isOffering()) {
                begin();
            } else {
                circle.offer(); // asks the user first; goes on in changed()
            }
        });
    }

    /** A server that passes it on has a limit. */
    private static Quality fit(Quality q, Place p) {
        if (p.most() < Integer.MAX_VALUE && q.compression() == Compression.LOSSLESS) {
            p.say("Lossless video needs a direct connection, so it goes out as H.264 here.");
        }
        return q.within(p.most());
    }

    /** Wayland: only the desktop knows the screens and windows, and asks the user itself. */
    private void choose(Quality quality, boolean sound) {
        if (front().isEmpty()) {
            show("Connect to a server first.");
            return;
        }
        dropNext(); // a dialog that is still open closes
        try {
            Cast c = new Cast(tools(), (quality.follows() ? Automatic.largest(quality) : quality).rate());
            next = c;
            Sender.thread("video-choose", () -> {
                try {
                    Source picked = c.await();
                    later(() -> {
                        if (next == c && picked != null) {
                            share(picked, quality, sound);
                        } else if (next == c) {
                            dropNext();
                        }
                    });
                } catch (IOException e) {
                    later(() -> {
                        if (next == c) {
                            logger().warn("The desktop does not let its screen be recorded: {}", e.getMessage());
                            say("Your desktop did not allow recording the screen.");
                            dropNext();
                        }
                    });
                }
            });
        } catch (IOException e) {
            logger().error("Cannot ask for a screen", e);
        }
    }

    private void dropNext() {
        if (next != null) {
            next.close();
            next = null;
        }
    }

    @Override
    public void change(Quality quality) {
        store().set("quality", quality.save());
        later(() -> {
            Quality q = sender == null || current == null ? null : place().map(p -> fit(quality, p)).orElse(quality);
            if (q != null && !q.equals(current.quality)) {
                wish = new Wish(current.source, q, current.sound);
                begin();
            }
        });
    }

    @Override
    public void stop() {
        later(() -> {
            stopSending();
            dropNext();
            leaveIfDone();
        });
    }

    /** Waits for the first look at the hardware, if it is still going on. */
    private void begin() {
        if (hardware != null) {
            beginNow();
            return;
        }
        Wish w = wish;
        hardware().whenComplete((h, e) -> later(() -> {
            if (wish != w || w == null || circle == null || !circle.isOffering()) {
                return; // something else happened in the meantime
            }
            if (h == null) {
                wish = null;
                say("The video cannot be made on this computer, see the log.");
                leaveIfDone();
            } else {
                beginNow();
            }
        }));
    }

    private void beginNow() {
        Wish w = wish;
        wish = null;
        endRecording("Stopped for a change"); // goes on with something else; the offer stays
        if (cast != null && !cast.is(w.source)) {
            cast.close();
            cast = null;
        }
        if (next != null && next.is(w.source)) {
            cast = next;
            next = null;
        }
        current = w;
        before = Map.of();
        automatic = w.quality.follows() ? new Automatic(w.quality, place().map(Place::most).orElse(Integer.MAX_VALUE)) : null;
        weak = new Weak();
        smaller = null;
        try {
            Quality first = automatic == null ? w.quality : automatic.now();
            Quality most = automatic == null ? w.quality : Automatic.largest(w.quality);
            int[] size = most.fit(w.source.width(), w.source.height());
            boolean sound = w.sound && w.source.kind() != Source.Kind.CAMERA;
            exchange.direct(shadowed(circle) ? Integer.MAX_VALUE : DIRECT);
            exchange.share(new Exchange.Info(size[0], size[1], sound, w.source.kind().name(), w.quality.compression()), first.needs(sound));
            logger().info("Sharing a {} with {}x{}, {} fps, {} kbit/s{}, {}, encoder {}{}", w.source.kind().name().toLowerCase(java.util.Locale.ROOT), size[0], size[1],
                    first.rate(), first.kilobits(), automatic == null ? "" : " to begin with", w.quality.compression(), w.quality.encoder().label,
                    sound ? ", sound with " + w.quality.audio() + " kbit/s" : "");
            exchange.pointing(pointing);
            overlay(pointing); // over something else now
            record(first);
            if (sound) {
                Exchange to = exchange;
                Sender s = new Sender(tools(), w.source, w.quality, hardware, p -> {}, logger());
                speaker = s;
                boolean[] head = new boolean[1];
                s.sound(ProcessHandle.current().pid(), (page, at) -> {
                    if (!head[0] && page.length > 0) {
                        head[0] = s.soundHeadReady();
                        if (head[0]) {
                            to.soundHead(s.soundHead());
                        }
                        return; // the head goes out by itself
                    }
                    to.sound(page, at);
                });
            }
            live = "You are sharing " + switch (w.source.kind()) {
                case SCREEN -> "your screen";
                case WINDOW -> "a window";
                case CAMERA -> "your camera";
            };
        } catch (IOException e) {
            logger().error("Cannot share", e);
        }
        showState();
    }

    /** Records with this quality. What is recorded already goes on until the first new picture is there. */
    private void record(Quality q) throws IOException {
        Sender old = sender;
        if (cast != null) {
            cast.rate(q.rate());
        }
        if (old != null && (cast != null || current.source.kind() == Source.Kind.CAMERA)) {
            old.close(); // can only be recorded once at a time
        }
        Exchange to = exchange;
        Quality second = smaller == null ? null : q.smaller();
        Sender s = new Sender(tools(), current.source, q, second, hardware, to::preview, logger());
        sender = s;
        boolean[] begun = new boolean[1];
        s.video((unit, at) -> {
            synchronized (air) {
                if (!begun[0]) {
                    begun[0] = true;
                    onAir = s;
                    to.rate(q.needs(true));
                    to.rateSmall(second == null ? 0 : second.needs(true));
                    if (old != null) {
                        logger().debug("Before: {}", old.summary());
                        old.close();
                    }
                }
                if (onAir == s) {
                    to.video(unit, at);
                }
            }
        }, (unit, at) -> {
            synchronized (air) {
                if (onAir == s) {
                    to.smallVideo(unit, at);
                }
            }
        }, why -> later(() -> {
            if (sender != s) {
                return;
            }
            if (!begun[0] && old != null && !old.isClosed()) {
                logger().warn("This quality does not work here, staying with the one before");
                sender = old;
                if (automatic != null) {
                    automatic.back();
                }
                return;
            }
            logger().warn("The video ended: {}", why);
            say("Your video ended: " + why);
            if (!begun[0]) {
                lookAgain();
            }
            stopSending();
            leaveIfDone();
        }));
    }

    /** Once a second: who gets which picture, and how good they are. */
    private void followConnections() {
        Quality now = automatic == null ? current.quality : automatic.now();
        Quality second = now.smaller();
        List<Fan.Flow> flows = exchange.flows();
        boolean had = smaller != null;
        if (second != null) {
            weak.look(flows, now.needs(true), second.needs(true), automatic != null && automatic.canLess(), (who, on) -> {
                logger().info(on ? "Somebody cannot keep up and gets the smaller picture" : "Trying the large picture for somebody again");
                exchange.small(who, on);
            });
            flows = exchange.flows();
        }
        unused = flows.stream().anyMatch(Fan.Flow::small) ? 0 : unused + 1;
        smaller = second != null && (unused == 0 || had && unused < KEPT) ? second : null;
        boolean changed = automatic != null && automatic.look(flows.stream().filter(f -> !f.small()).toList(), second != null);
        if (changed || had != (smaller != null)) {
            follow();
        }
        for (boolean small : new boolean[] {false, true}) {
            if (exchange.waitsFor(small)) {
                sender.whole(small);
            }
        }
    }

    /** Another quality, because of the connections. */
    private void follow() {
        Quality q = automatic == null ? current.quality : automatic.now();
        logger().info("Following the connections: {}p, {} fps, {} kbit/s{}", q.height(), q.rate(), q.kilobits(), smaller == null ? "" : ", and a smaller one");
        try {
            record(q);
        } catch (IOException e) {
            logger().error("Cannot change the quality", e);
        }
    }

    private void endRecording(String why) {
        if (sender != null) {
            logger().info("{}. {}", why, sender.summary());
            synchronized (air) {
                if (onAir != null) {
                    onAir.close(); // may still be the one before
                    onAir = null;
                }
            }
            sender.close();
            sender = null;
        }
        if (speaker != null) {
            speaker.close();
            speaker = null;
        }
        automatic = null;
    }

    private void stopSending() {
        wish = null;
        if (sender != null) {
            endRecording("Stopped sharing");
            exchange.stop();
            circle.withdraw();
            overlay(false);
            pointing(false); // the next video needs a new yes
        }
        if (cast != null) {
            cast.close();
            cast = null;
        }
        live = null;
        showState();
    }

    /** Nobody stays connected without a reason. */
    private void leaveIfDone() {
        if (circle != null && !shadowed(circle) && sender == null && wish == null && exchange.sharing().isEmpty()) {
            end();
        }
    }

    private void end() {
        stopSending();
        List.copyOf(watching.keySet()).forEach(this::close);
        Circle c = circle;
        circle = null;
        exchange = null;
        heard = null;
        announced.clear();
        relay.close();
        c.close();
    }

    private void showState() {
        String what = live;
        String text = viewersText();
        Picker p = picker;
        if (p != null) {
            Picker.onSwing(() -> p.live(what, text));
        }
        showWidget();
    }

    private String viewersText() {
        List<Person> who = exchange == null ? List.of() : exchange.viewers();
        return who.isEmpty() ? "Nobody is watching yet" : "Watching: " + who.stream().map(VideoModule::name).sorted().collect(Collectors.joining(", "));
    }

    // ---- the others

    private void join(Circle c) {
        if (circle == c) {
            return;
        }
        if (circle != null && shadowed(circle) && !shadowed(c) && busy()) {
            c.close(); // the video on the Shadow server goes on
            return;
        }
        if (circle != null) {
            end();
        }
        circle = c;
        c.hideFrom(p -> !mayWatch(p));
        Exchange x = new Exchange(c, this::mayWatch, new Exchange.Listener() {
            @Override
            public void shares(Person who, Exchange.Info info) {
                later(() -> {
                    if (watching.containsKey(who)) {
                        open(who, info); // goes on with something else
                    }
                    if (who.server() < 0 && announced.add(who)) {
                        shadowPlace().ifPresent(p -> p.say(name(who) + " shares " + what(info.kind()) + ". Right-click the name to watch."));
                    }
                    showWidget(); // the user decides there
                });
            }

            @Override
            public void preview(Person who, Preview picture) {
                small.put(who, picture.image());
                if (widget != null) {
                    widget.update();
                }
            }

            @Override
            public void passOn(Person from, Person to, boolean on) {
                later(() -> relay.passOn(from, to, on, 10_000));
            }

            @Override
            public void takeFrom(Person from, Person by) {
                later(() -> relay.takeFrom(from, by));
            }

            @Override
            public void pointing(Person on, int colour) {
                Stage s = stage;
                if (s != null) {
                    Picker.onSwing(() -> s.pointing(on, colour));
                }
            }

            @Override
            public void pointer(Person on, int who, String name, int colour, Point2D at, Pointers.Kind kind) {
                Stage s = stage;
                if (on != null && s != null) {
                    Picker.onSwing(() -> s.pointer(on, who, name, colour, at, kind));
                } else if (on == null) {
                    synchronized (lamp) {
                        if (overlay != null && at != null) {
                            overlay.move(who, name, colour, at.getX(), at.getY(), kind);
                        } else if (overlay != null) {
                            overlay.gone(who);
                        }
                    }
                }
            }

            @Override
            public void piece(Person from, byte[] piece) {
                arrived.put(from, System.nanoTime());
                relay.piece(from, piece);
            }

            @Override
            public void stopped(Person who) {
                later(() -> {
                    presence.received(who, "off"); // before its own message comes
                    announced.remove(who);
                    close(who);
                    signs();
                    leaveIfDone();
                    showWidget();
                });
            }

            @Override
            public void video(Person who, byte[] unit, int recorded) {
                Viewer v = viewers.get(who);
                if (v != null) {
                    v.video(unit, recorded);
                }
            }

            @Override
            public void sound(Person who, byte[] pages, int recorded) {
                Viewer v = viewers.get(who);
                if (v != null) {
                    v.sound(pages, recorded);
                }
            }

            @Override
            public void viewersChanged() {
                later(() -> {
                    showState();
                    signs();
                });
            }
        });
        x.relays(helps() && !shadowed(c));
        exchange = x;
        heard = x;
        c.onData(x::received).onJoin(x::joined).onChange(() -> {
            x.changed();
            later(() -> {
                if (circle == c) {
                    if (wish != null && c.isOffering()) {
                        begin();
                    } else if (sender != null && !c.isOffering()) { // left the channel
                        stopSending();
                        leaveIfDone();
                    }
                }
            });
        });
    }

    /** One place for all videos. */
    private Stage stage() throws InterruptedException, java.lang.reflect.InvocationTargetException {
        if (stage == null) {
            Stage[] made = new Stage[1];
            java.awt.EventQueue.invokeAndWait(() -> made[0] = new Stage(new Stage.Control() {
                @Override
                public void leave(Person who) {
                    later(() -> VideoModule.this.leave(who));
                }

                @Override
                public void volume(Person who, double volume) {
                    Viewer v = viewers.get(who);
                    if (v != null) {
                        v.setVolume(volume);
                    }
                }

                @Override
                public void point(Person who, Point2D at, Pointers.Kind kind) {
                    Exchange x = heard;
                    if (x != null) {
                        x.point(who, at, kind);
                    }
                }

                @Override
                public boolean is(String setting) {
                    return store().get(setting, setting.equals(Stage.POINT));
                }

                @Override
                public void set(String setting, boolean on) {
                    if (setting.equals(Stage.HELP)) {
                        help(on);
                        widget.update();
                    } else {
                        store().set(setting, on);
                    }
                }

                @Override
                public void usualVolume(double volume) {
                    store().set("volume", volume);
                }

                @Override
                public double usualVolume() {
                    return store().get("volume", 0.8);
                }

                @Override
                public void docked(boolean on) {
                    Panel d = dock;
                    if (d != null) {
                        d.setVisible(on);
                    }
                }

                @Override
                public java.awt.Rectangle place() {
                    try {
                        int[] p = java.util.Arrays.stream(store().get("window", "").split(",")).mapToInt(Integer::parseInt).toArray();
                        return p.length == 4 ? new java.awt.Rectangle(p[0], p[1], p[2], p[3]) : null;
                    } catch (NumberFormatException e) {
                        return null;
                    }
                }

                @Override
                public void place(java.awt.Rectangle last) {
                    store().set("window", last.x + "," + last.y + "," + last.width + "," + last.height);
                }
            }));
            Panel p = ui().dock("Videos", DockArea.RIGHT, () -> made[0]);
            p.onClosed(() -> later(() -> {
                if (dock == p) {
                    List.copyOf(watching.keySet()).forEach(this::leave);
                }
            }));
            stage = made[0];
            dock = p;
        }
        return stage;
    }

    private void open(Person who, Exchange.Info info) {
        Watching was = watching.get(who);
        if (exchange == null || !info.equals(exchange.sharing().get(who))) {
            close(who);
            return; // stopped again already
        }
        if (was != null) { // the new one stays where it was, also in full screen
            viewers.remove(who);
            was.viewer.close();
        }
        try {
            Stage s = stage();
            Screen[] made = new Screen[1];
            Hardware h = hardware;
            if (h == null) {
                hardware(); // for the next time; this one begins at once
            }
            Viewer v = new Viewer(tools(), info.width(), info.height(), info.compression(), h == null ? List.of() : h.unpacking(info.compression()),
                    (points, width) -> made[0].picture(points, width), logger());
            java.awt.EventQueue.invokeAndWait(() -> {
                made[0] = s.show(who, name(who), info.width(), info.height(), info.sound());
                v.setVolume(s.volume(who));
            });
            v.start();
            watching.put(who, new Watching(v, info));
            viewers.put(who, v);
            exchange.watch(who, true);
            logger().info("Watching {}: {}x{}{}, {}", who.name(), info.width(), info.height(), info.sound() ? " with sound" : "", info.compression());
        } catch (IOException | InterruptedException | java.lang.reflect.InvocationTargetException e) {
            logger().error("Cannot show the video", e);
            viewers.remove(who);
            watching.remove(who);
            clear(who);
        }
        showWidget();
    }

    /** The user does not want to see it any more. */
    private void leave(Person who) {
        close(who);
        if (exchange != null) {
            exchange.watch(who, false);
        }
        showWidget();
    }

    private void close(Person who) {
        viewers.remove(who);
        arrived.remove(who);
        Watching w = watching.remove(who);
        if (w != null) {
            logger().info("Stopped watching {}. {}", who.name(), w.viewer.summary());
            w.viewer.close();
            relay.ended(who);
            clear(who);
        }
    }

    /** Nothing of this person is shown any more. */
    private void clear(Person who) {
        Stage s = stage;
        Panel d = dock;
        if (s == null) {
            return;
        }
        if (watching.isEmpty()) {
            stage = null;
            dock = null;
            Picker.onSwing(() -> {
                s.close();
                d.remove();
            });
        } else {
            Picker.onSwing(() -> s.remove(who));
        }
    }

    /** Asks again about somebody whose video is there, but who is not connected. */
    private void ask(Person who) {
        Place p = place().filter(x -> x.id() == who.server()).orElse(null);
        if (p != null) {
            if (circle == null) {
                join(p.circle(KIND));
            }
            circle.ask();
        }
    }

    private void watchAgain(Client client) {
        if (exchange != null) {
            for (Map.Entry<Person, Exchange.Info> e : exchange.sharing().entrySet()) {
                if (e.getKey().id() == client.id() && e.getKey().server() == client.server().id() && !watching.containsKey(e.getKey())) {
                    open(e.getKey(), e.getValue());
                    return;
                }
            }
        }
        Server s = client.server();
        if (Tools.supported() && s.self().channel().equals(client.channel())) {
            boolean fresh = circle == null;
            if (fresh) {
                join(direct.circle(KIND, s));
            }
            circle.ask(); // perhaps the question was answered with no before
        } else {
            show(client.nickname() + " is not in your channel.");
        }
    }

    private static String what(String kind) {
        return switch (kind) {
            case "SCREEN" -> "a screen";
            case "WINDOW" -> "a window";
            default -> "a camera";
        };
    }

    private static String name(Person p) {
        return p.name().replaceAll("[\\p{Cntrl}\\p{Cf}]", "");
    }
}
