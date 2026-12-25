package com.github.ozanaaslan.ts3jbridge.video;

import com.github.ozanaaslan.ts3jbridge.api.event.Subscription;
import com.github.ozanaaslan.ts3jbridge.api.ui.Badge;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage;
import com.github.ozanaaslan.ts3jbridge.direct.Circle;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import com.github.ozanaaslan.ts3jbridge.shadow.ShadowEvent;
import com.github.ozanaaslan.ts3jbridge.shadow.ShadowModule;
import com.github.ozanaaslan.ts3jbridge.shadow.ShadowSession;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The channel on a Shadow server, or a private call. The server passes the video on, so it is uploaded once and nobody sees an address. A class
 * of its own, because the module Shadow may be missing. Only on the worker of the module, except where it says so.
 */
final class ShadowPlaces {

    private static final String SIGNS = "video-signs";

    private final VideoModule module;
    private final ShadowModule shadow;
    private final List<Subscription> subscriptions = new ArrayList<>();
    private volatile ShadowSession session;
    private Subscription menu;
    private Circle signs;

    ShadowPlaces(VideoModule module) {
        this.module = module;
        shadow = module.context().modules().instance("shadow", ShadowModule.class).orElseThrow();
        subscriptions.add(module.events().subscribe(ShadowEvent.Disconnected.class, e -> module.later(module::settle)));
        subscriptions.add(module.events().subscribe(ShadowEvent.Connected.class, e -> module.later(module::settle)));
        subscriptions.add(module.events().subscribe(ShadowEvent.Speaking.class, e -> module.later(module::settle)));
        subscriptions.add(module.events().subscribe(ShadowEvent.Moved.class, e -> module.later(module::settle)));
    }

    void close() {
        subscriptions.forEach(Subscription::unsubscribe);
        begin(null);
    }

    private void begin(ShadowSession s) {
        if (s != session) {
            if (menu != null) {
                menu.unsubscribe();
                menu = null;
            }
            if (signs != null) {
                signs.close();
                signs = null;
            }
            session = s;
            if (s != null) {
                menu = s.onMenu(p -> menu(s, p));
            }
        }
    }

    /**
     * The call the user talks in, or else the server with the microphone. While a video runs, it stays where it is as long
     * as that place is there.
     */
    private ShadowSession choose() {
        List<ShadowSession> all = shadow.sessions();
        ShadowSession last = session;
        if (last != null && module.isBusy() && all.contains(last)) {
            return last;
        }
        return all.stream().filter(s -> !s.isServer()).findFirst().or(() -> all.stream().findFirst()).orElse(null);
    }

    /** Where the user is now. */
    Optional<Place> now() {
        ShadowSession s = choose();
        begin(s);
        Optional<Circle> c = s == null ? Optional.empty() : s.circle(SIGNS);
        ShadowSession.Person me = s == null ? null : s.self().orElse(null);
        if (c.isEmpty() || me == null) {
            return Optional.empty();
        }
        if (c.get() != signs) {
            signs = c.get();
            signs.onData((who, data) -> module.later(() -> module.presence(who, new String(data, StandardCharsets.UTF_8))))
                    .onJoin(who -> module.later(() -> module.presence(who, "who"))); // whoever takes part in this has the module
        }
        return Optional.of(new Here(s, signs, me));
    }

    /** Whether the user looks at its tab. */
    boolean inFront() {
        ShadowSession s = session;
        ServerPage p = s == null ? null : s.page();
        return p != null && p.isInFront();
    }

    /** The one in the contacts, if the server knows that it is true; on any thread. */
    Optional<String> teamSpeak(String member) {
        ShadowSession s = session;
        return s == null ? Optional.empty() : s.people().stream().filter(p -> p.member().equals(member) && p.confirmed() && !p.teamSpeak().isEmpty())
                .map(ShadowSession.Person::teamSpeak).findFirst();
    }

    /** On TeamSpeak's thread. */
    private List<ServerPage.Item> menu(ShadowSession s, ShadowSession.Person p) {
        boolean me = s.self().map(ShadowSession.Person::id).orElse(-1) == p.id();
        return module.menu(p.id(), p.member().isEmpty() ? p.teamSpeak() : p.member(), me, s.video() > 0).stream().map(e -> ServerPage.Item.check(e.text(), e.checked(), e.action())).toList();
    }

    private record Here(ShadowSession session, Circle signs, ShadowSession.Person self) implements Place {

        @Override
        public long id() {
            return signs.server();
        }

        @Override
        public long channel() {
            return signs.channel();
        }

        @Override
        public int me() {
            return self.id();
        }

        @Override
        public List<Person> others() {
            return signs.people();
        }

        @Override
        public Circle circle(String kind) {
            return session.circle(kind).orElseThrow(() -> new IllegalStateException("The connection is gone"));
        }

        @Override
        public void toChannel(String text) {
            signs.send(text.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public void to(Person who, String text) {
            signs.send(who, text.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public Badge badge(int id) {
            return new Badge() {
                @Override
                public Badge show(BufferedImage picture) {
                    session.sign(id, "video", picture);
                    return this;
                }

                @Override
                public void remove() {
                    session.sign(id, "video", null);
                }
            };
        }

        @Override
        public void play(Tones tone) {
            byte[] wave = tone.wave();
            short[] sound = new short[(wave.length - 44) / 2];
            ByteBuffer.wrap(wave, 44, 2 * sound.length).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(sound);
            session.play(sound);
        }

        @Override
        public int most() {
            return session.video();
        }

        @Override
        public void say(String text) {
            ServerPage p = session.page();
            if (p != null) {
                p.event(ServerPage.Tone.NORMAL, text);
            }
        }
    }
}
