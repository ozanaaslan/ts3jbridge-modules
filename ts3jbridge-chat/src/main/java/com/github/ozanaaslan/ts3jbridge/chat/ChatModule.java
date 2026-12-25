package com.github.ozanaaslan.ts3jbridge.chat;

import com.github.ozanaaslan.ts3jbridge.api.client.Client;
import com.github.ozanaaslan.ts3jbridge.api.client.Server;
import com.github.ozanaaslan.ts3jbridge.api.event.sdk.TextMessageEvent;
import com.github.ozanaaslan.ts3jbridge.api.module.Module;
import com.github.ozanaaslan.ts3jbridge.api.module.ModuleInfo;
import com.github.ozanaaslan.ts3jbridge.api.sdk.TextMessageTargetMode;
import com.github.ozanaaslan.ts3jbridge.api.settings.Setting;
import com.github.ozanaaslan.ts3jbridge.api.ui.ChatArea;
import com.github.ozanaaslan.ts3jbridge.api.ui.UiAction;
import com.github.ozanaaslan.ts3jbridge.api.ui.WebPanel;
import com.github.ozanaaslan.ts3jbridge.direct.DirectModule;
import com.github.ozanaaslan.ts3jbridge.direct.Line;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import com.github.ozanaaslan.ts3jbridge.files.FilesModule;
import com.github.ozanaaslan.ts3jbridge.files.Transfer;
import com.github.ozanaaslan.ts3jbridge.files.Transfers;
import java.awt.Color;
import java.awt.EventQueue;
import java.awt.Font;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import javax.swing.JFileChooser;
import javax.swing.UIManager;

/**
 * Shows a page over the chat of TeamSpeak for everybody who also has this module. In a channel the text still goes
 * through the server, so that all can read it; private messages go over {@link Talks}, once both have agreed. In the
 * classic view the module only waits: nothing goes past TeamSpeak then.
 */
public final class ChatModule extends Module {

    private static final String[] PAGE = {"index.html", "chat.css", "icons.js", "emoji.js", "format.js", "chat.js"};
    private static final String KIND = "chat";
    private static final int MOST_SHOWN = 400;    // messages of one conversation
    private static final int LONGEST = 1_000_000; // characters, directly
    private static final int SERVER_LONGEST = 1024; // bytes, through the server

    private static final String WAITING = "Waiting for the connection";

    private final ScheduledExecutorService worker = thread("chat");
    private final ScheduledExecutorService fileWorker = thread("chat-files");
    private final SecureRandom random = new SecureRandom();
    private DirectModule direct;
    private FilesModule files;
    private Talks talks;
    private Keys keys;
    private Transfers transfers;
    private ChatArea area;
    private Path index;
    private WebPanel page; // only once there is something to show: until then the browser costs nothing
    private UiAction button;
    private Setting<Boolean> auto;
    private Setting<Boolean> autoSounds;
    private Setting<Boolean> pictures;
    private Setting<Integer> autoSize;
    private Setting<Boolean> sound;
    private Path media;
    private Gifs gifs;
    private volatile String searched = "";
    private Path ping;
    private volatile Conversation shown;
    private volatile ChatArea.Tab tab;
    private volatile boolean modern;
    private volatile Talks.Talk writingTo; // where Enter goes, null for the server
    private volatile ShadowChats shadow; // null without that module
    private boolean relaying; // only on TeamSpeak's thread

    // only on the worker
    private final Map<String, Conversation> conversations = new HashMap<>();
    private final Map<Long, Long> channels = new HashMap<>();
    private final Set<String> greeted = new HashSet<>();
    private boolean started;
    private List<Path> waiting = List.of(); // until the user agrees to the connection
    private String lastStatus = "";
    private String lastTheme = "";

    /** What one tab shows. */
    private static final class Conversation {
        final List<Message> messages = new ArrayList<>();
        final Map<String, Message> byId = new HashMap<>();
    }

    private static final class Message {
        String id;
        long number;
        boolean own;
        String uid;
        String name;
        long time = System.currentTimeMillis();
        String text = "";
        String state = "";
        boolean direct; // the user sent it that way
        Conversation in;
        // with a file
        final List<Transfer> transfers = new ArrayList<>();
        Media.Kind kind;
        Path shown;
        Path small; // the same for the list
        Path file; // where it is on this computer
        boolean wanted; // the user clicked to see it
        boolean preparing;
        String problem = "";
    }

    private static ScheduledExecutorService thread(String name) {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public void onEnable() throws Exception {
        direct = context().modules().instance("direct", DirectModule.class).orElseThrow();
        files = context().modules().instance("files", FilesModule.class).orElseThrow();
        auto = settings().check("auto", "Download pictures and GIFs of trusted people automatically", true)
                .help("Trusted people are those you always accept, and your TeamSpeak friends. From others they come after a click. Other files always wait for your click.")
                .onChange(v -> talks.later(this::options));
        autoSounds = settings().check("auto-sounds", "Download sounds of trusted people automatically", true).onChange(v -> talks.later(this::options));
        if (!store().get("sounds-apart", false)) { // it was one setting before
            autoSounds.set(auto.get());
            store().set("sounds-apart", true);
        }
        autoSize = settings().number("auto-size", "...up to this size in MB", 15, 1, 200);
        pictures = settings().check("pictures", "Show pictures and GIFs in the chat", true)
                .help("Otherwise there is only the name, and a button to show this one.")
                .onChange(v -> talks.later(() -> {
                    options();
                    conversations.values().stream().flatMap(c -> c.messages.stream()).filter(m -> m.kind != null).toList().forEach(m -> {
                        prepare(m);
                        put(m);
                    });
                    if (shadow != null) {
                        shadow.again();
                    }
                }));
        sound = settings().check("sound", "Play a sound for direct messages", true);
        modern = store().get("modern", true);
        if (!ui().hasBrowser()) {
            logger().warn("Reworked Chat needs the browser of the TeamSpeak client, which is not available here");
            return;
        }
        media = dataFolder().resolve("media");
        empty(media);
        gifs = new Gifs(dataFolder().resolve("gifs"), System.getProperty("ts3jbridge.chat.gifs", "https://media.giphy.com"));
        ping = ping(dataFolder().resolve("ping.wav"));
        keys = new Keys(identity(), n -> store().get(n, ""), (n, v) -> store().set(n, v));
        talks = new Talks(new TalkWorld(), keys, new TalkListener(), logger(), worker);
        talks.activate(modern);
        transfers = new Transfers(new FileWorld(), logger(), fileWorker);
        transfers.onOffer("chat", t -> talks.later(() -> offered(t)));
        transfers.onChange(t -> talks.later(() -> moved(t)));

        area = ui().chat();
        index = unpack();
        button = area.button("", "Reworked Chat with everybody who also uses it, or only the chat of TeamSpeak", () -> talks.later(this::toggle));
        area.onTab(t -> talks.later(() -> {
            tab = t;
            show();
        }));
        area.onSend(this::enter);
        area.onFiles(list -> {
            ChatArea.Tab t = tab;
            if (t == null || !modern || shown == null) {
                return false;
            }
            talks.later(() -> attach(list));
            return true;
        });
        peers().onMessage((from, text) -> talks.received(DirectModule.person(from), text));
        events().subscribe(TextMessageEvent.class, this::throughServer);
        ui().pluginsMenu().addAction("Reworked Chat on/off", () -> talks.later(this::toggle));
        worker.scheduleWithFixedDelay(() -> {
            try {
                look();
            } catch (RuntimeException e) {
                logger().debug("Chat: {}", e.toString());
            }
        }, 1, 2, TimeUnit.SECONDS);
        if (context().modules().find("shadow").flatMap(ModuleInfo::instance).isPresent()) {
            shadow = new ShadowChats(this);
        }
    }

    @Override
    public void onDisable() {
        if (shadow != null) {
            shadow.close();
        }
        if (talks != null) {
            transfers.close();
            talks.close();
        }
        worker.shutdownNow();
        fileWorker.shutdownNow();
    }

    /** Says hello in every new channel, and to whom the user writes. */
    private void look() {
        if (modern) {
            greet();
        }
        theme();
        show();
        if (shadow != null) {
            shadow.look();
        }
    }

    // ---- for the tabs of Shadow servers

    void later(Runnable what) {
        talks.later(what);
    }

    boolean isModern() {
        return modern;
    }

    boolean showsPictures() {
        return pictures.get();
    }

    /** Whether a file of a server comes without a click. It shows nobody where the user is, so everybody counts as trusted. */
    boolean loadsAlone(Media.Kind kind, long size) {
        return kind != Media.Kind.FILE && size <= autoSize.get() * 1_000_000L && (kind == Media.Kind.SOUND ? autoSounds : auto).get()
                && (kind == Media.Kind.SOUND || pictures.get());
    }

    Path index() {
        return index;
    }

    Path media() {
        return media;
    }

    FilesModule files() {
        return files;
    }

    void toggleLater() {
        talks.later(this::toggle);
    }

    // ---- who has the module

    private void greet() {
        for (Server s : teamSpeak().servers().connected()) {
            long channel = s.currentChannel().id();
            if (!Long.valueOf(channel).equals(channels.put(s.id(), channel))) {
                peers().sendToChannel(s, "hi").onError(e -> logger().debug("Could not greet the channel: {}", e.getMessage()));
            }
        }
        channels.keySet().removeIf(id -> teamSpeak().servers().connected().stream().noneMatch(s -> s.id() == id));
        partner().filter(p -> greeted.add(p.uid() + "/" + p.id())).ifPresent(talks::greet);
    }

    /** The other person of the private chat in front. */
    private Optional<Person> partner() {
        ChatArea.Tab t = tab;
        if (t == null || t.kind() != ChatArea.Kind.PRIVATE) {
            return Optional.empty();
        }
        return teamSpeak().servers().get(t.server()).clientByUid(t.uniqueId()).map(DirectModule::person);
    }

    /** The others in the channel who have the module. */
    private List<Person> others() {
        if (tab == null || tab.kind() != ChatArea.Kind.CHANNEL) {
            return List.of();
        }
        return teamSpeak().servers().get(tab.server()).currentChannel().clients().stream().filter(c -> !c.isSelf()).map(DirectModule::person)
                .filter(p -> talks.get(p.uid()) != null && talks.get(p.uid()).has && !direct.blocks(p)).toList();
    }

    // ---- which conversation is there

    private String key(ChatArea.Tab t) {
        Server s = teamSpeak().servers().get(t.server());
        return switch (t.kind()) {
            case PRIVATE -> s.uniqueId() + "/" + t.uniqueId();
            case CHANNEL -> s.uniqueId() + "#" + s.currentChannel().id();
            case SERVER -> "";
        };
    }

    private Conversation conversation(String key) {
        return conversations.computeIfAbsent(key, k -> new Conversation());
    }

    /** Decides whether the page covers the chat in front, and what it shows. */
    private void show() {
        Conversation now = null;
        Talks.Talk talk = null;
        try {
            if (tab != null && tab.kind() != ChatArea.Kind.SERVER) {
                String key = key(tab);
                talk = tab.kind() == ChatArea.Kind.PRIVATE ? talks.get(key) : null;
                if (tab.kind() == ChatArea.Kind.PRIVATE ? talk != null && (talk.has || talk.isDirect()) : !others().isEmpty()) {
                    now = conversation(key);
                }
            }
        } catch (RuntimeException e) {
            // not connected
        }
        boolean chat = tab != null && tab.kind() != ChatArea.Kind.SERVER;
        button.setText(!modern && chat ? "Modern view" : now == null ? "" : "Classic view"); // while it is off, nobody may be known who has it
        writingTo = modern && talk != null && talk.isDirect() ? talk : null;
        if (!modern) {
            now = null;
        }
        if (now != shown) {
            shown = now;
            waiting = List.of();
            lastStatus = "";
            if (now != null && page == null) {
                page = area.cover(index);
                page.onMessage(text -> talks.later(() -> fromPage(text)));
            }
            if (page != null) {
                page.setVisible(now != null);
            }
            if (now != null && started) {
                open();
            }
        }
        status();
    }

    private void toggle() {
        modern = !modern;
        store().set("modern", modern);
        talks.activate(modern);
        if (modern) {
            channels.clear();
            greeted.clear();
            greet();
        }
        show();
        if (shadow != null) {
            shadow.show();
        }
    }

    private void open() {
        page.send(Json.of(Map.of("do", "open", "messages", shown.messages.stream().map(this::json).toList(),
                "hint", tab.kind() == ChatArea.Kind.PRIVATE ? "No messages yet. Write below as always, or drop files here." : "Everybody in the channel can read what you write. Files and pictures go to those who also have Reworked Chat.")));
    }

    private List<Talks.Talk> asks() {
        if (tab == null) {
            return List.of();
        }
        List<String> here = new ArrayList<>(others().stream().map(Person::uid).toList());
        if (tab.kind() == ChatArea.Kind.PRIVATE) {
            here.add(key(tab));
        }
        return here.stream().map(talks::get).filter(t -> t != null && t.state == Talks.State.ASKED).toList();
    }

    private void status() {
        if (shown == null || !started) {
            return;
        }
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("do", "status");
        s.put("attach", true);
        s.put("asks", asks().stream().map(t -> Map.of("uid", t.uid, "name", name(t.who.name()))).toList());
        String lock = "";
        String text;
        String action = "";
        if (tab.kind() == ChatArea.Kind.PRIVATE) {
            Talks.Talk t = talks.get(key(tab));
            String name = name(t.who.name());
            s.put("name", name);
            s.put("number", t.key == null ? "" : keys.number(t.key));
            switch (t.state) {
                case OPEN -> {
                    lock = "open";
                    text = "Direct and encrypted with " + name + (t.trust == Keys.Trust.VERIFIED ? ", verified" : "");
                    action = t.trust == Keys.Trust.VERIFIED ? "Disconnect" : "Verify";
                }
                case CONNECTING -> {
                    lock = "wait";
                    text = "Connecting with " + name + ". Your messages wait until then";
                    action = "Use the server instead";
                }
                case CHANGED -> {
                    lock = "bad";
                    text = "Stopped: is this " + name + "?";
                    action = "Use the server instead";
                }
                case INVITED -> {
                    lock = "wait";
                    text = "Through the server until " + name + " accepts";
                    action = "Cancel";
                }
                default -> {
                    text = "Through the TeamSpeak server";
                    action = t.state == Talks.State.ASKED ? "" : "Chat directly and encrypted";
                }
            }
        } else {
            List<Person> all = others();
            text = "Through the server. " + (all.size() == 1 ? name(all.get(0).name()) + " also has" : all.size() + " others also have") + " Reworked Chat";
        }
        s.put("lock", lock);
        s.put("text", text);
        s.put("action", action);
        String json = Json.of(s);
        if (!json.equals(lastStatus)) {
            lastStatus = json;
            page.send(json);
        }
    }

    // ---- messages

    private void add(Conversation in, Message m) {
        if (in.byId.putIfAbsent(m.id, m) != null) {
            return;
        }
        m.in = in;
        in.messages.add(m);
        if (in.messages.size() > MOST_SHOWN) {
            in.byId.remove(in.messages.remove(0).id);
        }
        put(m);
    }

    private void put(Message m) {
        if (m.in == shown && started) {
            page.send(Json.of(Map.of("do", "put", "message", json(m))));
        }
    }

    private Map<String, Object> json(Message m) {
        Map<String, Object> j = new LinkedHashMap<>();
        j.put("id", m.id);
        j.put("own", m.own);
        j.put("uid", m.uid);
        j.put("name", m.name);
        j.put("time", m.time);
        j.put("text", m.text);
        j.put("state", m.state);
        if (m.kind != null) {
            j.put("file", file(m));
        }
        return j;
    }

    private Message own(long number) {
        Message m = new Message();
        m.own = true;
        m.number = number;
        m.id = "o" + Long.toHexString(number);
        m.uid = "";
        m.name = "You";
        return m;
    }

    /** What TeamSpeak shows too: messages that went through the server. */
    private void throughServer(TextMessageEvent e) {
        if (relaying || e.ffIgnored() != 0 || e.targetMode() == TextMessageTargetMode.SERVER) {
            return;
        }
        talks.later(() -> {
            Server s = teamSpeak().servers().get(e.connectionId());
            boolean own = e.fromID() == s.self().id();
            String key;
            if (e.targetMode() == TextMessageTargetMode.CHANNEL) {
                key = s.uniqueId() + "#" + s.currentChannel().id();
            } else {
                key = s.uniqueId() + "/" + (own ? s.client(e.toID()).uniqueId() : e.fromUniqueIdentifier());
            }
            Message m = own ? own(random.nextLong()) : new Message();
            if (!own) {
                m.id = "s" + Long.toHexString(random.nextLong());
                m.uid = e.fromUniqueIdentifier();
                m.name = name(e.fromName());
            }
            m.text = e.message();
            add(conversation(key), m);
        });
    }

    /** Enter in TeamSpeak's field, on its UI thread. */
    private boolean enter(String text) {
        Talks.Talk to = writingTo;
        Optional<Gifs.Link> gif = modern && shown != null ? Gifs.link(text) : Optional.empty();
        if (gif.isPresent()) {
            talks.later(() -> gif(gif.get(), false, to == null ? () -> { } : () -> say(to, text)));
            return to != null; // otherwise the link goes through the server too, for those who only see text
        }
        if (to == null) {
            return false;
        }
        if (text.length() > LONGEST) {
            toast("That is too long. Send it as a file instead.");
            return true;
        }
        talks.later(() -> say(to, text));
        return true;
    }

    private void say(Talks.Talk to, String text) {
        Message m = own(random.nextLong());
        m.text = text;
        m.direct = true;
        m.state = to.state == Talks.State.OPEN ? "" : WAITING;
        add(conversation(to.uid), m);
        talks.send(to.who, m.number, Safe.join(new byte[] {'T'}, Safe.text(text)));
        relay(to.who, text, true, () -> { });
    }

    /**
     * Other modules get a direct message like every other one: answers such as !ja, and commands. The server is not
     * involved. Like with TeamSpeak's own messages, a module can hide it.
     *
     * @param then on the worker, unless a module hides it
     */
    private void relay(Person who, String text, boolean own, Runnable then) {
        ui().withQt(window -> {
            boolean hidden = false;
            if (Safe.text(text).length <= SERVER_LONGEST) { // longer ones do not exist in TeamSpeak
                relaying = true;
                try {
                    Client self = teamSpeak().servers().get(who.server()).self();
                    hidden = events().post(new TextMessageEvent(who.server(), TextMessageTargetMode.CLIENT.value(), own ? who.id() : self.id(), own ? self.id() : who.id(),
                            own ? self.nickname() : who.name(), own ? self.uniqueId() : who.clientUid(), text, 0)).isCancelled();
                } catch (RuntimeException e) {
                    logger().debug("Other modules did not get a direct message: {}", e.toString()); // not connected any more
                } finally {
                    relaying = false;
                }
            }
            if (!hidden) {
                talks.later(then);
            }
        });
    }

    /** From the page: code. */
    private void say(String text) {
        Talks.Talk to = writingTo;
        if (to != null) {
            say(to, text);
        } else if (Safe.text(text).length > SERVER_LONGEST) {
            toast("The server only takes " + SERVER_LONGEST + " characters. Connect directly, or send it as a file.");
            return;
        } else if (tab.kind() == ChatArea.Kind.PRIVATE) {
            partner().ifPresent(p -> client(p).sendMessage(text).onError(e -> toast(e.getMessage())));
        } else {
            teamSpeak().servers().get(tab.server()).currentChannel().sendMessage(text).onError(e -> toast(e.getMessage()));
        }
        page.send(Json.of(Map.of("do", "sent")));
    }

    private Client client(Person p) {
        return teamSpeak().servers().get(p.server()).client(p.id());
    }

    private void received(Talks.Talk talk, byte[] message) {
        if (message.length == 0 || message.length > 4 * LONGEST) {
            return;
        }
        String text = new String(message, 1, message.length - 1, StandardCharsets.UTF_8);
        if (message[0] == 'F') {
            transfers.received(talk.who, text);
        } else if (message[0] == 'T') {
            Message m = new Message();
            m.id = "d" + Long.toHexString(random.nextLong());
            m.uid = talk.who.clientUid();
            m.name = name(talk.who.name());
            m.text = text;
            relay(talk.who, text, false, () -> {
                add(conversation(talk.uid), m);
                tell(talk);
            });
        }
    }

    /** Something new from this person: like TeamSpeak does it for its own messages. */
    private void tell(Talks.Talk from) {
        area.openPrivate(from.who.server(), from.who.id(), from.who.clientUid(), from.who.name(), false);
        if (sound.get()) {
            teamSpeak().sdk().playWaveFile(from.who.server(), ping.toString());
        }
    }

    // ---- files

    private void attach(List<Path> list) {
        if (shown == null) {
            return;
        }
        boolean here = tab.kind() == ChatArea.Kind.PRIVATE;
        List<Person> to = here ? partner().stream().toList() : others();
        if (to.isEmpty()) {
            toast("Nobody is here to receive it.");
            return;
        }
        List<Person> fresh = to.stream().filter(p -> !direct.trusts(p) && !agreed(p)).toList();
        if (!fresh.isEmpty()) {
            waiting = List.copyOf(list);
            String who = fresh.size() == 1 ? name(fresh.get(0).name()) : fresh.size() + " people";
            page.send(Json.of(Map.of("do", "confirm", "text", "Sending connects you directly with " + who + ", who could then see your IP address.")));
            return;
        }
        send(list, to, here);
    }

    private boolean agreed(Person p) {
        Talks.Talk t = talks.get(p.uid());
        return t != null && (t.isDirect() || t.state == Talks.State.INVITED);
    }

    private void send(List<Path> list, List<Person> to, boolean here) {
        for (Path file : list) {
            Message m = own(random.nextLong());
            m.kind = Media.kind(file.getFileName().toString());
            try {
                for (Person p : to) {
                    m.transfers.add(transfers.offer(p, file, "chat", m.id + (here ? "|p" : "|c")));
                }
            } catch (IOException e) {
                toast(Files.isDirectory(file) ? "Folders cannot be sent. Pack it into a ZIP file first." : e.getMessage());
                continue;
            }
            m.file = file;
            add(shown, m);
            prepare(m);
        }
        to.forEach(talks::agree); // sending something means agreeing
    }

    private void offered(Transfer t) {
        String[] note = t.note().split("\\|", -1);
        if (note.length != 2 || !note[0].matches("o[0-9a-f]{1,16}")) {
            t.decline();
            return;
        }
        Person who = t.person();
        Talks.Talk talk = talks.get(who.uid());
        Conversation in = conversation(who.uid());
        if (note[1].equals("c")) {
            Client c = client(who);
            Server s = c.server();
            if (c.channel().equals(s.currentChannel())) {
                in = conversation(s.uniqueId() + "#" + s.currentChannel().id());
            }
        }
        Message m = new Message();
        m.id = "f" + t.id();
        m.uid = who.clientUid();
        m.name = name(who.name());
        m.kind = Media.kind(t.name());
        m.transfers.add(t);
        add(in, m);
        if (talk != null && note[1].equals("p")) {
            tell(talk);
        }
        if (m.kind != Media.Kind.FILE && (m.kind == Media.Kind.SOUND ? autoSounds : auto).get() && t.size() <= autoSize.get() * 1_000_000L && direct.trusts(who)) {
            t.accept(media);
        }
    }

    private Message with(Transfer t) {
        String id = t.isSending() ? t.note().split("\\|")[0] : "f" + t.id();
        return conversations.values().stream().map(c -> c.byId.get(id)).filter(m -> m != null).findFirst().orElse(null);
    }

    private void moved(Transfer t) {
        Message m = with(t);
        if (m != null) {
            if (!m.own && t.state() == Transfer.State.DONE) {
                m.file = t.file();
                prepare(m);
            }
            put(m);
        }
    }

    /** Whether the user wants to see it, and not only its name. */
    private boolean visible(Message m) {
        return m.kind != Media.Kind.FILE && (m.kind == Media.Kind.SOUND || m.wanted || pictures.get());
    }

    /** Pictures and sounds are read on a thread of their own, once they are here and wanted. */
    private void prepare(Message m) {
        if (!visible(m) || m.file == null || m.preparing) {
            return;
        }
        m.preparing = true;
        Path file = m.file;
        Talks.daemon("chat-media", () -> {
            Path ready = null;
            Path less = null;
            String problem = "";
            try {
                ready = Media.show(file, m.kind, media);
                less = Media.small(ready, m.kind, media);
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                problem = "It cannot be shown";
                logger().info("Cannot show a {}: {}", m.kind.word(), e.getMessage());
            }
            Path path = less == null ? null : ready;
            Path small = less;
            String why = problem;
            talks.later(() -> {
                m.shown = path;
                m.small = small;
                m.problem = why;
                put(m);
            });
        });
    }

    private Map<String, Object> file(Message m) {
        Transfer first = m.transfers.get(0);
        List<List<Object>> acts = new ArrayList<>();
        double part = -1;
        String status = size(first.size());
        List<Transfer> open = m.transfers.stream().filter(t -> !t.state().isOver()).toList();
        long done = m.transfers.stream().filter(t -> t.state() == Transfer.State.DONE).count();
        String who = name(first.person().name());
        if (m.own && m.transfers.size() > 1) {
            status += ", " + done + " of " + m.transfers.size() + " people have it";
            if (!open.isEmpty()) {
                part = m.transfers.stream().mapToDouble(ChatModule::part).average().orElse(0);
                acts.add(List.of("cancel", "Cancel", false));
            }
        } else {
            switch (first.state()) {
                case OFFERED -> {
                    if (m.own) {
                        status += ", waiting until " + who + " takes it";
                        acts.add(List.of("cancel", "Cancel", false));
                    } else {
                        acts.add(List.of("accept", m.kind == Media.Kind.FILE ? "Download" : "Show", true));
                        if (m.kind != Media.Kind.FILE && !direct.trusts(first.person())) {
                            acts.add(List.of("always", "Always from " + who, false));
                        }
                        acts.add(List.of("decline", "Decline", false));
                        if (!first.problem().isEmpty()) {
                            status += ". " + first.problem();
                        }
                    }
                }
                case RUNNING, WAITING, PAUSED -> {
                    part = part(first);
                    status = size(first.done()) + " of " + status;
                    if (first.state() == Transfer.State.RUNNING) {
                        double rate = first.rate();
                        status += rate < 1 ? "" : ", " + size((long) rate) + "/s, " + time((first.size() - first.done()) / rate) + " left";
                    } else if (!first.problem().isEmpty()) {
                        status += ". " + first.problem();
                    }
                    acts.add(first.isPausedHere() ? List.of("resume", "Resume", true) : List.of("pause", "Pause", false));
                    acts.add(List.of("cancel", "Cancel", false));
                }
                case DONE -> {
                    if (m.own) {
                        status += ", delivered";
                    } else if (m.kind == Media.Kind.FILE) {
                        acts.add(List.of("reveal", "Show in folder", false));
                    } else {
                        acts.add(List.of("save", "Save", false));
                    }
                }
                default -> status = first.problem().isEmpty() ? first.state() == Transfer.State.DECLINED ? "Declined" : "Cancelled" : first.problem();
            }
        }
        if (m.kind != Media.Kind.FILE && m.file != null && !visible(m)) {
            acts.add(0, List.of("show", "Show", false));
        }
        if (!m.problem.isEmpty()) {
            status += ". " + m.problem;
        }
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("name", first.name());
        f.put("kind", m.kind.word());
        f.put("path", m.shown == null || !visible(m) ? "" : m.shown.toUri().toString());
        f.put("small", m.small == null || !visible(m) ? "" : m.small.toUri().toString());
        f.put("status", status);
        f.put("part", part);
        f.put("acts", acts);
        return f;
    }

    private static double part(Transfer t) {
        return t.state() == Transfer.State.DONE ? 1 : t.size() == 0 ? 0 : (double) t.done() / t.size();
    }

    private void act(Message m, String what) {
        if (what.equals("show") || what.equals("accept") || what.equals("always")) {
            m.wanted = true;
            prepare(m);
            put(m);
        }
        for (Transfer t : List.copyOf(m.transfers)) {
            switch (what) {
                case "always", "accept" -> {
                    if (what.equals("always")) {
                        direct.trust(t.person());
                    }
                    t.accept(m.kind == Media.Kind.FILE ? files.folder() : media);
                }
                case "decline" -> t.decline();
                case "pause" -> t.pause();
                case "resume" -> t.resume();
                case "cancel" -> t.cancel();
                case "reveal" -> {
                    if (t.file() != null) {
                        files.reveal(t.file());
                    }
                }
                case "save" -> {
                    if (t.file() != null) {
                        try {
                            toast("Saved as " + files.keep(t.file(), t.name()));
                        } catch (IOException e) {
                            toast("It could not be saved in the folder for files.");
                        }
                    }
                }
                default -> { }
            }
        }
    }

    // ---- the page

    private void fromPage(String message) {
        int end = message.indexOf('\n');
        String what = end < 0 ? message : message.substring(0, end);
        String rest = end < 0 ? "" : message.substring(end + 1);
        if (what.equals("start")) {
            started = true;
            lastStatus = "";
            lastTheme = "";
            theme();
            options();
            if (shown != null) {
                open();
            }
            status();
            return;
        }
        if (shown == null) {
            return;
        }
        if (!common(what, rest)) {
            page(what, rest);
        }
    }

    /** What is the same in every chat. */
    boolean common(String what, String rest) {
        switch (what) {
            case "gif-search" -> {
                searched = rest;
                ui().browse(Gifs.search(rest));
            }
            case "set" -> {
                String[] p = rest.split("\n");
                Setting<Boolean> s = switch (p[0]) {
                    case "auto" -> auto;
                    case "auto-sounds" -> autoSounds;
                    case "pictures" -> pictures;
                    default -> null;
                };
                if (s != null && p.length == 2) {
                    s.set(Boolean.parseBoolean(p[1]));
                }
            }
            case "insert" -> area.insert(rest);
            case "copy" -> EventQueue.invokeLater(() -> Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(rest), null));
            case "link" -> ui().browse(rest);
            default -> {
                return false;
            }
        }
        return true;
    }

    private void page(String what, String rest) {
        switch (what) {
            case "agree", "always", "decline" -> (rest.isEmpty() ? partner() : direct.find(rest)).ifPresent(p -> {
                if (what.equals("decline")) {
                    talks.decline(p);
                } else {
                    if (what.equals("always")) {
                        direct.trust(p);
                    }
                    talks.agree(p);
                }
            });
            case "leave" -> partner().ifPresent(talks::leave);
            case "key" -> partner().ifPresent(p -> talks.acceptKey(p, rest.equals("verified")));
            case "attach" -> choose();
            case "shadow", "shadow-call" -> {
                String[] p = rest.split("\n", 2);
                Message m = shown.byId.get(p[0]);
                if (shadow != null && m != null && p.length == 2) {
                    shadow.follow(p[1], m.own ? "" : m.uid, what.equals("shadow-call"));
                }
            }
            case "gifs" -> gifs();
            case "gif-link" -> Gifs.link(rest).ifPresentOrElse(l -> gif(l, true, () -> { }), () -> toast("This is not the link of a GIF. Open one on Giphy and copy its link."));
            case "gif" -> knownGif(rest).ifPresent(p -> gif(p, shown, true));
            case "gif-forget" -> {
                forgetGif(rest);
                gifs();
            }
            case "send" -> {
                boolean here = tab.kind() == ChatArea.Kind.PRIVATE;
                send(waiting, here ? partner().stream().toList() : others(), here);
                waiting = List.of();
            }
            case "say" -> say(rest);
            case "act" -> {
                String[] p = rest.split("\n");
                Message m = p.length == 2 ? shown.byId.get(p[0]) : null;
                if (m != null) {
                    act(m, p[1]);
                }
            }
            default -> { }
        }
    }

    // ---- GIFs

    /** Gets it from Giphy and sends it here. @param otherwise if there is no such GIF */
    private void gif(Gifs.Link link, boolean fromPage, Runnable otherwise) {
        Conversation then = shown;
        toast("Getting the GIF from Giphy...");
        gif(link, file -> gif(file, then, fromPage), () -> {
            toast("This GIF could not be loaded from Giphy.");
            otherwise.run();
        });
    }

    /** One of the two follows, on the worker. */
    void gif(Gifs.Link link, Consumer<Path> then, Runnable otherwise) {
        Talks.daemon("chat-gif", () -> {
            try {
                Path file = gifs.get(link, searched);
                talks.later(() -> then.accept(file));
            } catch (IOException | RuntimeException e) {
                logger().info("Could not get a GIF: {}", e.toString());
                talks.later(otherwise);
            }
        });
    }

    /** One that was sent before. */
    Optional<Path> knownGif(String name) {
        Optional<Path> file = gifs.find(name);
        file.ifPresent(p -> {
            try {
                gifs.used(p);
            } catch (IOException e) {
                logger().debug("Chat: {}", e.toString());
            }
        });
        return file;
    }

    void forgetGif(String name) {
        try {
            gifs.forget(name);
        } catch (IOException e) {
            logger().info("A GIF could not be removed: {}", e.toString());
        }
    }

    private void gif(Path file, Conversation then, boolean fromPage) {
        if (shown == null || shown != then) { // never to somebody else, because the tab was changed meanwhile
            toast("Another chat is open now, so the GIF was not sent. It is under GIF.");
            return;
        }
        page.send(Json.of(Map.of("do", fromPage ? "sent" : "quiet")));
        attach(List.of(file));
    }

    private void gifs() {
        page.send(gifsJson());
    }

    String gifsJson() {
        return Json.of(Map.of("do", "gifs", "list", gifs.all().stream().map(p -> {
            String name = p.getFileName().toString();
            return Map.of("file", name, "name", name.substring(0, name.lastIndexOf('-')).replace('-', ' '), "path", p.toUri().toString());
        }).toList()));
    }

    private void choose() {
        Conversation then = shown;
        choose(list -> {
            if (shown == then) { // never to somebody else, because the tab was changed meanwhile
                attach(list);
            } else {
                toast("Another chat is open now, so nothing was sent.");
            }
        });
    }

    /** @param then on the worker */
    void choose(Consumer<List<Path>> then) {
        EventQueue.invokeLater(() -> {
            JFileChooser chooser = new JFileChooser();
            chooser.setMultiSelectionEnabled(true);
            chooser.setApproveButtonText("Send");
            if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                List<Path> list = Arrays.stream(chooser.getSelectedFiles()).map(java.io.File::toPath).toList();
                talks.later(() -> then.accept(list));
            }
        });
    }

    /** For the settings in the page. */
    private void options() {
        if (started) {
            page.send(optionsJson());
        }
        if (shadow != null) {
            shadow.send(optionsJson());
        }
    }

    String optionsJson() {
        return Json.of(Map.of("do", "options", "values", Map.of("auto", auto.get(), "auto-sounds", autoSounds.get(), "pictures", pictures.get()), "shadow", shadow != null, "callFor", shadow == null ? 0 : shadow.callFor()));
    }

    private void toast(String text) {
        if (page != null) {
            page.send(Json.of(Map.of("do", "toast", "text", text)));
        }
    }

    /** The colours and the font of TeamSpeak. */
    private void theme() {
        String json = themeJson();
        if (!json.equals(lastTheme)) {
            lastTheme = json;
            if (started) {
                page.send(json);
            }
            if (shadow != null) {
                shadow.send(json);
            }
        }
    }

    String themeJson() {
        Color back = color("TextArea.background", color("Panel.background", Color.WHITE));
        Color text = color("TextArea.foreground", color("Label.foreground", Color.BLACK));
        boolean dark = light(back) < 128;
        if (Math.abs(light(back) - light(text)) < 70) {
            text = dark ? Color.WHITE : Color.BLACK;
        }
        Color high = color("textHighlight", new Color(0x2F6FB0));
        Color link = Math.abs(light(high) - light(back)) < 60 ? mix(high, text, 0.45) : high;
        Font font = UIManager.getFont("Label.font");
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("back", css(back));
        c.put("text", css(text));
        c.put("high", css(link));
        c.put("on", light(link) < 150 ? "#ffffff" : "#000000");
        c.put("card", css(mix(back, text, 0.045)));
        c.put("line", css(mix(back, text, 0.15)));
        c.put("quiet", css(mix(back, text, 0.62)));
        c.put("c-key", dark ? "#c792ea" : "#8a2da5");
        c.put("c-text", dark ? "#a5d6a7" : "#2f7d3b");
        c.put("c-num", dark ? "#f0b070" : "#b05a10");
        c.put("size", (font == null ? 13 : Math.max(12, Math.min(20, font.getSize()))) + "px");
        return Json.of(Map.of("do", "theme", "colors", c));
    }

    private static Color color(String key, Color fallback) {
        Color c = UIManager.getColor(key);
        return c == null ? fallback : new Color(c.getRGB());
    }

    private static double light(Color c) {
        return 0.2126 * c.getRed() + 0.7152 * c.getGreen() + 0.0722 * c.getBlue();
    }

    private static Color mix(Color a, Color b, double t) {
        return new Color((int) Math.round(a.getRed() + (b.getRed() - a.getRed()) * t), (int) Math.round(a.getGreen() + (b.getGreen() - a.getGreen()) * t),
                (int) Math.round(a.getBlue() + (b.getBlue() - a.getBlue()) * t));
    }

    private static String css(Color c) {
        return String.format("#%06x", c.getRGB() & 0xffffff);
    }

    // ---- small things

    static String name(String name) {
        String clean = name.replaceAll("[\\p{Cntrl}\\p{Cf}]", "").strip();
        return clean.length() > 40 ? clean.substring(0, 40) + "..." : clean;
    }

    private static String size(long bytes) {
        return FilesModule.size(bytes);
    }

    private static String time(double seconds) {
        return FilesModule.time(seconds);
    }

    /** The user's own key; only they can read the file. */
    private Safe.Identity identity() throws IOException {
        Path file = dataFolder().resolve("identity.key");
        if (Files.exists(file)) {
            try {
                return Safe.Identity.load(Files.readAllBytes(file));
            } catch (GeneralSecurityException | RuntimeException e) {
                logger().warn("The key for the chat is damaged; others will be told that it is new");
            }
        }
        Safe.Identity fresh = Safe.Identity.create();
        Files.createDirectories(dataFolder());
        Files.deleteIfExists(file);
        if (Files.getFileStore(dataFolder()).supportsFileAttributeView("posix")) {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        }
        Files.write(file, fresh.save());
        return fresh;
    }

    /** Pictures that others sent only stay until the next start. */
    private static void empty(Path folder) throws IOException {
        Files.createDirectories(folder);
        try (Stream<Path> all = Files.list(folder)) {
            for (Path p : all.toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private Path unpack() throws IOException {
        Path target = dataFolder().resolve("page");
        Files.createDirectories(target);
        for (String name : PAGE) {
            try (InputStream in = ChatModule.class.getResourceAsStream("/page/" + name)) {
                byte[] fresh = in.readAllBytes();
                Path file = target.resolve(name);
                if (!Files.exists(file) || !Arrays.equals(fresh, Files.readAllBytes(file))) {
                    Files.write(file, fresh);
                }
            }
        }
        return target.resolve("index.html");
    }

    /** Two soft tones as a WAV file. */
    private static Path ping(Path file) throws IOException {
        int rate = 48000;
        int n = rate * 28 / 100;
        ByteBuffer b = ByteBuffer.allocate(44 + 2 * n).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + 2 * n).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1)
                .putShort((short) 1).putInt(rate).putInt(2 * rate).putShort((short) 2).putShort((short) 16).put("data".getBytes(StandardCharsets.US_ASCII)).putInt(2 * n);
        for (int i = 0; i < n; i++) {
            double t = (double) i / rate;
            double v = tone(t, 660) + tone(t - 0.09, 880);
            b.putShort((short) (v * 5500));
        }
        Files.write(file, b.array());
        return file;
    }

    private static double tone(double t, double pitch) {
        return t < 0 ? 0 : Math.sin(2 * Math.PI * pitch * t) * Math.min(1, t / 0.006) * Math.exp(-t * 16);
    }

    private void tellThroughServer(Person to, String text) {
        try {
            peers().sendTo(client(to), text).onError(e -> logger().debug("Could not tell {}: {}", to.name(), e.getMessage()));
        } catch (RuntimeException e) {
            logger().debug("Could not tell {}: {}", to.name(), e.toString());
        }
    }

    private final class TalkListener implements Talks.Listener {
        @Override
        public void changed(Talks.Talk talk) {
            if (talk.state == Talks.State.NONE && conversations.containsKey(talk.uid)) {
                int lost = 0;
                for (Message m : conversation(talk.uid).messages) {
                    if (m.direct && m.state.isEmpty() || m.state.equals(WAITING)) {
                        m.state = "Not delivered";
                        lost++;
                        put(m);
                    }
                }
                if (lost > 0 && (!modern || !talk.has)) { // the page that would show it is gone
                    teamSpeak().printToCurrentTab("[b]Reworked Chat:[/b] " + (lost == 1 ? "Your last message" : "Your last " + lost + " messages") + " to "
                            + name(talk.who.name()).replace("[", "\\[") + " did not arrive. Please send again what matters.");
                }
            }
            if (button != null) {
                show();
            }
        }

        @Override
        public void received(Talks.Talk talk, byte[] message) {
            ChatModule.this.received(talk, message);
        }

        @Override
        public void delivered(Talks.Talk talk, long id) {
            Message m = conversation(talk.uid).byId.get("o" + Long.toHexString(id));
            if (m != null && m.kind == null) {
                m.state = "Delivered";
                put(m);
            }
        }
    }

    private final class TalkWorld implements Talks.World {
        @Override
        public Optional<Person> find(String uid) {
            return direct.find(uid);
        }

        @Override
        public void tell(Person to, String text) {
            tellThroughServer(to, text);
        }

        @Override
        public String me(Person other) {
            Server s = teamSpeak().servers().get(other.server());
            return DirectModule.person(s.self()).uid();
        }

        @Override
        public boolean trusts(Person who) {
            return direct.trusts(who);
        }

        @Override
        public boolean blocks(Person who) {
            return direct.blocks(who);
        }

        @Override
        public void expect(String id, Person who, Consumer<Line> handler) {
            direct.expect(KIND, id, who, handler);
        }

        @Override
        public void refuse(String id, Person who) {
            direct.refuse(KIND, id, who);
        }

        @Override
        public void connect(String id, Person who, Consumer<Line> handler) {
            direct.connect(KIND, id, who, handler);
        }
    }

    /** Files of the chat: even their names only travel over the encrypted connection. */
    private final class FileWorld implements Transfers.World {
        @Override
        public Optional<Person> find(String uid) {
            return direct.find(uid);
        }

        @Override
        public void tell(Person to, String text) {
            talks.send(to, random.nextLong(), Safe.join(new byte[] {'F'}, Safe.text(text)));
        }

        @Override
        public boolean blocks(Person who) {
            return direct.blocks(who);
        }

        @Override
        public void expect(String id, Person who, Consumer<Line> handler) {
            talks.expectFile(id, who, handler);
        }

        @Override
        public void refuse(String id, Person who) {
            direct.refuse(KIND, id, who);
        }

        @Override
        public void connect(String id, Person who, Consumer<Line> handler) {
            talks.connectFile(id, who, handler);
        }

        @Override
        public void keep(List<String> lines) {
            // they end with TeamSpeak
        }
    }
}
