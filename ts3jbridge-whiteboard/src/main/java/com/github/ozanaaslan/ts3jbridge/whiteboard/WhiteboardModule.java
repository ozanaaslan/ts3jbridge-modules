package com.github.ozanaaslan.ts3jbridge.whiteboard;

import com.github.ozanaaslan.ts3jbridge.api.client.Channel;
import com.github.ozanaaslan.ts3jbridge.api.client.Server;
import com.github.ozanaaslan.ts3jbridge.api.module.Module;
import com.github.ozanaaslan.ts3jbridge.api.ui.DockArea;
import com.github.ozanaaslan.ts3jbridge.api.ui.WebPanel;
import com.github.ozanaaslan.ts3jbridge.direct.Circle;
import com.github.ozanaaslan.ts3jbridge.direct.DirectModule;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.awt.Color;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.swing.UIManager;

/** A whiteboard for every channel. One is shown at a time, in a dock on the right. */
public final class WhiteboardModule extends Module {

    private static final String KIND = "whiteboard";
    private static final String[] PAGE = {"index.html", "before.js", "board.css", "board.js", "LICENSES.txt", "react.production.min.js",
        "react-dom.production.min.js", "excalidraw.production.min.js"};

    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "whiteboard");
        t.setDaemon(true);
        return t;
    });
    private static final Person SERVER = new Person(-1, 0, "", "");

    private DirectModule direct;
    private volatile ShadowBoards shadow; // null without that module
    private Path page;

    // everything below only on the worker
    private Shown shown;
    private WebPanel panel;
    private boolean started; // the page is there
    private boolean ready;   // Excalidraw is there, for this board

    /** The open board. */
    private static final class Shown {
        long server;
        long channel;
        String name;
        Path file;
        Board board;
        Circle circle;
        boolean changed;
        boolean kept;    // by a Shadow server, not here
        boolean known;   // all that is there has arrived
        boolean fresh;   // something here may be new there
    }

    @Override
    public void onEnable() throws Exception {
        direct = context().modules().instance("direct", DirectModule.class).orElseThrow();
        page = unpack();
        direct.register(KIND, "a whiteboard", circle -> later(() -> {
            Channel c = teamSpeak().servers().get(circle.server()).channel(circle.channel());
            show(c);
            join(circle);
        }));
        hooks().channelMenu("Open Whiteboard", this::open);
        hooks().hotkey("open", "Open the whiteboard of your channel", () -> {
            if (shadow != null && shadow.inFront()) {
                openHere();
            } else {
                teamSpeak().servers().current().ifPresent(s -> open(s.self().channel()));
            }
        });
        if (context().modules().find("shadow").flatMap(com.github.ozanaaslan.ts3jbridge.api.module.ModuleInfo::instance).isPresent()) {
            shadow = new ShadowBoards(this);
        }
        worker.scheduleWithFixedDelay(() -> safely(this::save), 3, 3, TimeUnit.SECONDS);
    }

    @Override
    public void onDisable() throws Exception {
        if (direct != null) {
            direct.unregister(KIND);
        }
        if (shadow != null) {
            shadow.close();
        }
        later(this::save);
        worker.shutdown();
        worker.awaitTermination(3, TimeUnit.SECONDS);
    }

    private void later(Runnable what) {
        try {
            worker.execute(() -> safely(what));
        } catch (RejectedExecutionException e) {
            // the module is off
        }
    }

    private void safely(Runnable what) {
        try {
            what.run();
        } catch (RuntimeException e) {
            logger().error("Whiteboard", e);
        }
    }

    // ---- opening and closing

    void open(Channel channel) {
        if (!ui().hasBrowser()) {
            show("The whiteboard needs the browser of the TeamSpeak client, which is not available here.");
            return;
        }
        later(() -> {
            show(channel);
            if (shown.circle == null && here()) {
                join(direct.circle(KIND, channel.server()));
                shown.circle.ask();
            }
        });
    }

    /** The board of the channel on a Shadow server. */
    void openHere() {
        if (!ui().hasBrowser()) {
            show("The whiteboard needs the browser of the TeamSpeak client, which is not available here.");
            return;
        }
        later(() -> shadow.now(KIND).ifPresent(this::show));
    }

    /** The user is in another channel there, or connected again: the board goes with them. */
    void follow() {
        later(() -> {
            if (shown != null && shown.kept) {
                shadow.now(KIND).ifPresentOrElse(this::show, this::status);
            }
        });
    }

    private void show(ShadowBoards.Place at) {
        if (shown == null || shown.circle != at.circle()) {
            Shown old = shown;
            boolean same = old != null && old.kept && old.channel == at.id() && old.server == at.circle().server();
            if (old != null) {
                leave();
            }
            Shown s = new Shown();
            s.kept = true;
            s.server = at.circle().server();
            s.channel = at.id();
            s.name = at.name();
            s.board = same ? old.board : new Board(); // what was drawn without a connection is not lost
            s.fresh = same;
            shown = s;
            logger().info("Opened the whiteboard of a channel on a Shadow server");
            if (panel != null && started) {
                begin();
            }
            open();
            join(at.circle());
        } else {
            open();
        }
    }

    private void show(Channel channel) {
        long server = channel.server().id();
        if (shown != null && (shown.server != server || shown.channel != channel.id())) {
            leave();
        }
        if (shown == null) {
            Shown s = new Shown();
            s.server = server;
            s.channel = channel.id();
            s.name = channel.name();
            s.file = dataFolder().resolve("boards").resolve(fileName(channel.server(), channel.id()));
            try {
                s.board = Board.load(s.file);
            } catch (IOException e) {
                throw new IllegalStateException("Cannot read " + s.file, e); // rather than starting empty and overwriting it
            }
            shown = s;
            logger().info("Opened the whiteboard of {}: {} message(s)", s.name, s.board.all().size());
            if (panel != null && started) {
                begin();
            }
        }
        open();
    }

    private void open() {
        if (panel == null) {
            started = false;
            ready = false;
            WebPanel p = ui().webDock("Whiteboard", DockArea.RIGHT, page);
            panel = p;
            p.onMessage(text -> later(() -> {
                if (panel == p) {
                    fromPage(text);
                }
            }));
            p.onClosed(() -> later(() -> {
                if (panel == p) {
                    leave();
                    panel = null;
                    p.remove();
                }
            }));
        }
        panel.setTitle("Whiteboard: " + shown.name);
        panel.show();
        status();
    }

    /** Closing means leaving: nobody stays connected without seeing it. */
    private void leave() {
        save();
        logger().info("Closed the whiteboard of {}", shown.name);
        if (shown.circle != null) {
            shown.circle.close();
        }
        shown = null;
    }

    private boolean here() {
        try {
            Server s = teamSpeak().servers().get(shown.server);
            return s.isConnected() && s.self().channel().id() == shown.channel;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ---- others

    private void join(Circle circle) {
        Shown s = shown;
        if (s.circle == circle) {
            return;
        }
        s.circle = circle;
        circle.onData((who, data) -> later(() -> {
            if (shown == s) {
                fromPerson(who, new String(data, StandardCharsets.UTF_8));
            }
        }));
        circle.onJoin(who -> later(() -> {
            if (shown == s && s.kept) {
                if (who.id() == SERVER.id()) {
                    circle.send(SERVER, bytes("?")); // now also after the connection was lost
                }
            } else if (shown == s) {
                s.board.all().forEach(m -> circle.send(who, bytes(m)));
            }
        }));
        circle.onChange(() -> later(() -> {
            if (shown == s) {
                status();
            }
        }));
        if (!s.kept) {
            circle.people().forEach(who -> s.board.all().forEach(m -> circle.send(who, bytes(m))));
        }
        status();
    }

    private void fromPerson(Person who, String message) {
        List<String> lines = lines(message);
        String news = null;
        switch (lines.get(0)) {
            case "E" -> news = shown.board.merge(lines.subList(1, lines.size()), null);
            case "F" -> news = lines.size() == 2 ? shown.board.picture(lines.get(1)) : null;
            case "P" -> {
                if (lines.size() == 2 && lines.get(1).matches("-?[\\d.]{1,12}\t-?[\\d.]{1,12}")) {
                    toPage("P\n" + who.id() + "\t" + name(who) + "\t" + lines.get(1));
                }
            }
            case "Z" -> {
                shown.known = shown.kept;
                if (shown.fresh) {
                    shown.fresh = false;
                    shown.board.all().forEach(m -> shown.circle.send(SERVER, bytes(m)));
                }
                status();
            }
            default -> { }
        }
        if (news != null) {
            shown.changed = true;
            toPage(news);
            for (Person p : shown.kept ? List.<Person>of() : shown.circle.people()) { // not everybody is connected with everybody
                if (!p.equals(who)) {
                    shown.circle.send(p, bytes(news));
                }
            }
        }
    }

    // ---- the page

    private void fromPage(String message) {
        if (message.equals("start")) {
            started = true;
            begin();
            return;
        }
        if (shown == null) {
            return;
        }
        List<String> lines = lines(message);
        switch (lines.get(0)) {
            case "ready" -> {
                ready = true;
                logger().debug("The page is ready");
                shown.board.all().forEach(panel::send);
                panel.send("D");
                status();
            }
            case "share" -> share();
            case "E" -> {
                List<String> newer = new ArrayList<>();
                String news = shown.board.merge(lines.subList(1, lines.size()), newer);
                toAll(news);
                if (!newer.isEmpty()) {
                    toPage("E\n" + String.join("\n", newer)); // it was drawing on something that somebody else changed
                }
            }
            case "F" -> toAll(shown.board.picture(lines.get(1)));
            case "P" -> {
                if (shown.kept) {
                    shown.circle.send(SERVER, bytes(message));
                } else if (shown.circle != null) {
                    shown.circle.send(bytes(message));
                }
            }
            default -> { }
        }
    }

    private void toAll(String news) {
        if (news != null) {
            shown.changed = true;
            if (shown.kept) {
                shown.fresh |= !shown.known;
                if (shown.known) {
                    shown.circle.send(SERVER, bytes(news));
                }
            } else if (shown.circle != null) {
                shown.circle.send(bytes(news));
            }
        }
    }

    private void begin() {
        ready = false;
        panel.send("B\n" + (dark() ? "dark" : "light"));
        status();
    }

    private void toPage(String message) {
        if (ready) { // otherwise it gets the whole board when it is
            panel.send(message);
        }
    }

    private void share() {
        if (shown.kept) {
            return;
        }
        Circle c = shown.circle;
        if (c != null && (c.isOffering() || !c.people().isEmpty())) {
            logger().info("Stopped sharing the whiteboard");
            c.close();
            shown.circle = null;
            status();
        } else if (here()) {
            if (c == null) {
                join(direct.circle(KIND, teamSpeak().servers().get(shown.server)));
            }
            logger().info("Offering the whiteboard to the channel");
            shown.circle.offer();
        } else {
            panel.send("S\nJoin this channel first to share its whiteboard\t0\tShare\t1");
        }
    }

    private void status() {
        if (panel == null || !started) {
            return;
        }
        Circle c = shown.circle;
        List<Person> people = c == null ? List.of() : c.people();
        boolean on = c != null && (c.isOffering() || !people.isEmpty());
        if (shown != null && shown.kept) {
            boolean there = shadow.now(KIND).filter(p -> p.circle() == c).isPresent();
            shown.known &= there;
            panel.send("S\n" + (!there ? "Not connected. What you draw is sent later." : !shown.known ? "Loading..." : people.isEmpty() ? "Kept on the server for everybody in this channel"
                    : "With " + people.stream().map(WhiteboardModule::name).sorted().collect(Collectors.joining(", "))) + "\t" + (shown.known ? 1 : 0) + "\t\t0");
            toPage("W\n" + people.stream().map(p -> p.id() + "\t" + name(p)).collect(Collectors.joining("\n")));
            return;
        }
        String text = !people.isEmpty() ? "Drawing with " + people.stream().map(WhiteboardModule::name).sorted().collect(Collectors.joining(", "))
                : on ? "Shared, waiting for others to accept" : "Only on this computer";
        panel.send("S\n" + text + "\t" + (people.isEmpty() ? 0 : 1) + "\t" + (on ? "Stop" : "Share") + "\t" + (on ? 0 : 1));
        toPage("W\n" + people.stream().map(p -> p.id() + "\t" + name(p)).collect(Collectors.joining("\n")));
    }

    // ---- small things

    private void save() {
        if (shown != null && shown.changed && !shown.kept) {
            try {
                shown.board.save(shown.file);
                logger().debug("Saved the whiteboard");
                shown.changed = false;
            } catch (IOException e) {
                logger().warn("Could not save the whiteboard: {}", e.toString());
            }
        }
    }

    private static List<String> lines(String message) {
        return Arrays.asList(message.split("\n", -1));
    }

    private static byte[] bytes(String message) {
        return message.getBytes(StandardCharsets.UTF_8);
    }

    private static String name(Person p) {
        return p.name().replaceAll("[\\p{Cntrl}\\p{Cf}]", "");
    }

    static String fileName(Server server, long channel) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(server.uniqueId().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 8) + "-" + channel + ".board";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean dark() {
        Color c = UIManager.getColor("Panel.background");
        return c != null && c.getRed() + c.getGreen() + c.getBlue() < 384;
    }

    /** The browser needs real files. */
    private Path unpack() throws IOException {
        Path target = dataFolder().resolve("page");
        List<String> names = new ArrayList<>(List.of(PAGE));
        try (InputStream in = WhiteboardModule.class.getResourceAsStream("/page/excalidraw-assets/files.txt")) {
            new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().filter(l -> !l.isBlank()).forEach(l -> names.add("excalidraw-assets/" + l.strip()));
        }
        for (String name : names) {
            Path file = target.resolve(name);
            Files.createDirectories(file.getParent());
            try (InputStream in = WhiteboardModule.class.getResourceAsStream("/page/" + name)) {
                byte[] fresh = in.readAllBytes();
                // virus scanners look at new files for seconds, so only write what changed
                if (!Files.exists(file) || !Arrays.equals(fresh, Files.readAllBytes(file))) {
                    Files.write(file, fresh);
                }
            }
        }
        return target.resolve("index.html");
    }
}
