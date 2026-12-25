package com.github.ozanaaslan.ts3jbridge.whiteboard;

import com.github.ozanaaslan.ts3jbridge.api.event.Subscription;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage;
import com.github.ozanaaslan.ts3jbridge.direct.Circle;
import com.github.ozanaaslan.ts3jbridge.shadow.ShadowEvent;
import com.github.ozanaaslan.ts3jbridge.shadow.ShadowModule;
import com.github.ozanaaslan.ts3jbridge.shadow.ShadowSession;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The boards of channels on a Shadow server, which keeps them. A class of its own, because the module Shadow may be missing. */
final class ShadowBoards {

    /** The channel of the user there. @param server its name @param id of the channel */
    record Place(String server, long id, String name, Circle circle) {}

    private final WhiteboardModule module;
    private final ShadowModule shadow;
    private final List<Subscription> subscriptions = new ArrayList<>();
    private final Map<ShadowSession, Subscription> menus = new IdentityHashMap<>();

    ShadowBoards(WhiteboardModule module) {
        this.module = module;
        shadow = module.context().modules().instance("shadow", ShadowModule.class).orElseThrow();
        subscriptions.add(module.events().subscribe(ShadowEvent.Connected.class, e -> {
            menus();
            module.follow();
        }));
        subscriptions.add(module.events().subscribe(ShadowEvent.Disconnected.class, e -> module.follow()));
        subscriptions.add(module.events().subscribe(ShadowEvent.Speaking.class, e -> module.follow()));
        subscriptions.add(module.events().subscribe(ShadowEvent.Moved.class, e -> module.follow()));
        menus();
    }

    synchronized void close() {
        subscriptions.forEach(Subscription::unsubscribe);
        menus.values().forEach(Subscription::unsubscribe);
    }

    private synchronized void menus() {
        List<ShadowSession> now = shadow.sessions();
        menus.keySet().removeIf(s -> !now.contains(s));
        now.stream().filter(ShadowSession::isServer).forEach(s -> menus.computeIfAbsent(s, x -> s.onChannelMenu(c ->
                c.id() == s.self().map(ShadowSession.Person::channel).orElse(0) && s.may("whiteboard.use") && session().filter(first -> first == s).isPresent()
                        ? List.of(ServerPage.Item.of("Open Whiteboard", module::openHere)) : List.of())));
    }

    /** Whether the user looks at its tab. */
    boolean inFront() {
        return session().filter(s -> s.page().isInFront()).isPresent();
    }

    private Optional<ShadowSession> session() {
        return shadow.sessions().stream().filter(ShadowSession::isServer).findFirst();
    }

    Optional<Place> now(String kind) {
        ShadowSession s = session().filter(x -> x.may("whiteboard.use")).orElse(null);
        int channel = s == null ? 0 : s.self().map(ShadowSession.Person::channel).orElse(0);
        return s == null ? Optional.empty() : s.circle(kind).filter(c -> c.channel() == channel)
                .map(c -> new Place(s.name(), channel, s.channels().stream().filter(x -> x.id() == channel).map(ShadowSession.Channel::name).findFirst().orElse(""), c));
    }
}
