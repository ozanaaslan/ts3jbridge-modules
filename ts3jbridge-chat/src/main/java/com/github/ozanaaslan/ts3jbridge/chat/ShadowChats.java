package com.github.ozanaaslan.ts3jbridge.chat;

import com.github.ozanaaslan.ts3jbridge.api.event.Subscription;
import com.github.ozanaaslan.ts3jbridge.shadow.ShadowEvent;
import com.github.ozanaaslan.ts3jbridge.shadow.ShadowModule;
import com.github.ozanaaslan.ts3jbridge.shadow.ShadowSession;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** The chats of all Shadow servers the user is on, each in its own tab. */
final class ShadowChats {

    private final ChatModule module;
    private final List<Subscription> subscriptions = new ArrayList<>();
    private final Map<ShadowSession, ShadowChat> all = new IdentityHashMap<>(); // on the worker of the module

    ShadowChats(ChatModule module) {
        this.module = module;
        subscriptions.add(module.events().subscribe(ShadowEvent.Connected.class, e -> module.later(() -> begin(e.session()))));
        subscriptions.add(module.events().subscribe(ShadowEvent.Closed.class, e -> module.later(() -> {
            ShadowChat gone = all.remove(e.session());
            if (gone != null) {
                gone.end();
            }
        })));
        subscriptions.add(module.events().subscribe(ShadowEvent.Message.class, e -> to(e, c -> c.got(e))));
        subscriptions.add(module.events().subscribe(ShadowEvent.Log.class, e -> to(e, c -> c.got(e))));
        subscriptions.add(module.events().subscribe(ShadowEvent.Problem.class, e -> to(e, c -> c.toast(e.text()))));
        module.context().modules().instance("shadow", ShadowModule.class)
                .ifPresent(m -> m.sessions().forEach(s -> module.later(() -> begin(s))));
    }

    private void to(ShadowEvent e, Consumer<ShadowChat> what) {
        module.later(() -> {
            ShadowChat chat = all.get(e.session());
            if (chat != null) {
                what.accept(chat);
            }
        });
    }

    private void begin(ShadowSession s) {
        if (s.isServer() && !all.containsKey(s)) { // calls stay as they are: they have no files, and nothing is kept
            all.put(s, new ShadowChat(module, this, s));
        }
    }

    void close() {
        subscriptions.forEach(Subscription::unsubscribe);
        all.values().forEach(ShadowChat::end);
        all.clear();
    }

    void show() {
        all.values().forEach(ShadowChat::show);
    }

    void look() {
        all.values().forEach(ShadowChat::look);
    }

    void again() {
        all.values().forEach(ShadowChat::again);
    }

    void send(String json) {
        all.values().forEach(c -> c.send(json));
    }

    /** How long a request for a call counts, in milliseconds. */
    long callFor() {
        return module.context().modules().instance("shadow", ShadowModule.class).map(ShadowModule::callFor).orElse(0L);
    }

    /** A link with shadow://, here or on a TeamSpeak server. */
    void follow(String link, String from, boolean sure) {
        module.context().modules().instance("shadow", ShadowModule.class).ifPresent(s -> s.follow(link, from, sure));
    }
}
