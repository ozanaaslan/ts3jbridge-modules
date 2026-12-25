package com.github.ozanaaslan.ts3jbridge.direct;

import com.github.ozanaaslan.ts3jbridge.api.client.Client;
import com.github.ozanaaslan.ts3jbridge.api.client.Server;
import com.github.ozanaaslan.ts3jbridge.api.module.Module;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Direct connections between people: everybody of a channel ({@link #circle}) or one person ({@link #connect}). Other modules name this one in "depends" and get it with
 * {@code modules().instance("direct", DirectModule.class)}. It asks the user before anything is connected.
 */
public final class DirectModule extends Module {

    private Circles circles;
    private Questions questions;

    @Override
    public void onEnable() {
        questions = new Questions(ui(), store(), teamSpeak().contacts());
        Circles.Post post = new Circles.Post() {
            @Override
            public long channel(long server) {
                try {
                    Server s = server(server);
                    return s.isConnected() ? s.self().channel().id() : 0;
                } catch (RuntimeException e) {
                    return 0; // the connection ended this moment
                }
            }

            @Override
            public List<Person> here(long server) {
                try {
                    Server s = server(server);
                    Client me = s.self();
                    return me.channel().clients().stream().filter(c -> !c.equals(me)).map(DirectModule::person).toList();
                } catch (RuntimeException e) {
                    return List.of();
                }
            }

            @Override
            public int me(long server) {
                return server(server).self().id();
            }

            @Override
            public void toChannel(long server, String text) {
                peers().sendToChannel(server(server), text).onError(e -> logger().warn("Could not ask the channel: {}", e.getMessage()));
            }

            @Override
            public void toPerson(Person to, String text) {
                peers().sendTo(server(to.server()).client(to.id()), text).onError(e -> logger().warn("Could not ask {}: {}", to.name(), e.getMessage()));
            }

            private Server server(long id) {
                return teamSpeak().servers().get(id);
            }
        };
        circles = new Circles(post, questions, () -> new Net(true), logger(), Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "direct");
            t.setDaemon(true);
            return t;
        }));
        peers().onMessage((from, text) -> circles.received(person(from), text));
        ui().pluginsMenu().addAction("Trusted people...", questions::showTrusted);
    }

    /** This client as the circles know them. */
    public static Person person(Client c) {
        return new Person(c.server().id(), c.id(), c.server().uniqueId() + "/" + c.uniqueId(), c.nickname());
    }

    /** The person with this {@link Person#uid()}, if they are on a server of the user now. */
    public Optional<Person> find(String uid) {
        for (Server s : teamSpeak().servers().connected()) {
            try {
                String start = s.uniqueId() + "/";
                if (uid.startsWith(start)) {
                    Optional<Client> c = s.clientByUid(uid.substring(start.length()));
                    if (c.isPresent()) {
                        return c.map(DirectModule::person);
                    }
                }
            } catch (RuntimeException e) {
                // the connection ended this moment
            }
        }
        return Optional.empty();
    }

    /**
     * A thing that people can do together.
     *
     * @param kind short and the same for everybody, letters and digits
     * @param what for the question "Nova wants to share ... with you", such as "a whiteboard"
     * @param accepted the user accepted somebody's offer: set the handlers of the circle and show it
     */
    public void register(String kind, String what, Consumer<Circle> accepted) {
        if (!kind.matches("[A-Za-z0-9]{1,20}")) {
            throw new IllegalArgumentException("kind: " + kind);
        }
        circles.register(kind, new Circles.Kind(what, accepted));
    }

    /** Ends everything of this kind. */
    public void unregister(String kind) {
        circles.unregister(kind);
    }

    /** The circle in the user's current channel on this server. The same one until it is closed. */
    public Circle circle(String kind, Server server) {
        return circles.circle(kind, server.id(), server.self().channel().id());
    }

    /**
     * Lets one person connect, who may be in another channel. For something the user has offered to them, such as a
     * file: this module does not ask, so the user must know that the other person could see their IP address.
     * May be called again after a restart; the person is recognized by their unique ID.
     *
     * @param id of the thing on both sides, letters and digits
     * @param handler gets every connection, on a thread of its own, and may block
     */
    public void expect(String kind, String id, Person who, Consumer<Line> handler) {
        check(kind, id);
        circles.expect(kind, id, who, handler);
    }

    /** They cannot connect for this any more. Open connections stay. */
    public void refuse(String kind, String id, Person who) {
        circles.refuse(kind, id, who);
    }

    /**
     * Connects with somebody who {@link #expect expects} it, after the user has agreed: this sends them the user's
     * address. Without a connection nothing happens; try again after some seconds.
     */
    public void connect(String kind, String id, Person who, Consumer<Line> handler) {
        check(kind, id);
        circles.connect(kind, id, who, handler);
    }

    private static void check(String kind, String id) {
        if (!kind.matches("[A-Za-z0-9]{1,20}") || !id.matches("[A-Za-z0-9]{1,40}")) {
            throw new IllegalArgumentException("kind or id: " + kind + ", " + id);
        }
    }

    /** The user always accepts this person: chosen here before, or a TeamSpeak friend while that setting is on. */
    public boolean trusts(Person who) {
        return !questions.blocks(who) && questions.trusts(who);
    }

    /** The user said "always" for this person in the other module. It can be taken back under "Trusted people...". */
    public void trust(Person who) {
        questions.remember(who);
    }

    /** Nothing from them should be shown, and nothing goes to them. */
    public boolean blocks(Person who) {
        return questions.blocks(who);
    }

    @Override
    public void onDisable() {
        if (circles != null) {
            circles.close();
        }
    }
}
