package com.github.ozanaaslan.ts3jbridge.chat;

import com.github.ozanaaslan.ts3jbridge.api.event.Subscription;
import com.github.ozanaaslan.ts3jbridge.api.ui.UiAction;
import com.github.ozanaaslan.ts3jbridge.api.ui.WebPanel;
import com.github.ozanaaslan.ts3jbridge.files.FilesModule;
import com.github.ozanaaslan.ts3jbridge.shadow.ShadowEvent;
import com.github.ozanaaslan.ts3jbridge.shadow.ShadowSession;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleConsumer;

/**
 * The page in the tab of a Shadow server. The server passes everything on, so it does not matter who else has this
 * module: the others see the same as text and links. A class of its own, because the module Shadow may be missing.
 */
final class ShadowChat {

    private static final int MOST = 400;

    private static final class Message {
        String id;
        String chat;
        boolean own;
        String uid;
        String teamSpeak; // empty if it is not confirmed
        String name;
        String face = "";
        long time = System.currentTimeMillis();
        String text;
        ShadowSession.Shared file; // or null
        Media.Kind kind = Media.Kind.FILE;
        double part = -1;
        Path here;
        Path shown;
        Path small;
        String saved = "";
        String problem = "";
        boolean wanted;
    }

    private final ChatModule module;
    private final ShadowChats all;
    // on the worker of the module
    private final Map<String, List<Message>> chats = new HashMap<>();
    private final java.util.Set<String> more = new java.util.HashSet<>(); // chats of which the server has older messages
    private final ShadowSession session;
    private boolean ended;
    private final List<Subscription> here = new ArrayList<>(); // to this session
    private WebPanel page;
    private final UiAction button;
    private volatile String chat = ShadowSession.CHANNEL;
    private boolean started;
    private String lastStatus = "";
    private static long number; // the files of all chats are in one folder

    ShadowChat(ChatModule module, ShadowChats all, ShadowSession s) {
        this.module = module;
        this.all = all;
        session = s;
        chat = s.chatInFront();
        button = s.page().button("", "Reworked Chat, or only text", module::toggleLater);
        here.add(s.onChat(id -> module.later(() -> {
            chat = id;
            show();
        })));
        here.add(s.onWrite((where, text) -> module.isModern() && covers(where) && Gifs.link(text).map(l -> {
            module.later(() -> gif(l));
            return true;
        }).orElse(false)));
        show();
    }

    /** The tab is gone, or the module stops. */
    void end() {
        ended = true;
        here.forEach(Subscription::unsubscribe);
        here.clear();
        button.remove();
        if (page != null) {
            page.remove();
        }
        page = null;
        started = false;
        chats.clear();
        more.clear();
    }

    /** The first tab says what happens on the server; that stays TeamSpeak's. */
    private static boolean covers(String chat) {
        return !chat.equals(ShadowSession.SERVER);
    }

    private List<Message> messages() {
        return chats.computeIfAbsent(chat, k -> new ArrayList<>());
    }

    /** After every change of the tab or of the setting. */
    void show() {
        if (ended) {
            return;
        }
        boolean now = module.isModern() && covers(chat);
        button.setText(!covers(chat) ? "" : module.isModern() ? "Classic view" : "Modern view");
        if (now && page == null) {
            page = session.page().cover(module.index());
            page.onMessage(text -> module.later(() -> fromPage(text)));
        }
        if (page != null) {
            page.setVisible(now);
        }
        if (now && started) {
            page.send(Json.of(Map.of("do", "open", "messages", messages().stream().map(this::json).toList(), "all", chat.startsWith("t"), "more", more.contains(chat),
                    "hint", "No messages yet. Write below as always, or drop files here.")));
            status();
        }
    }

    /** Again and again. */
    void look() {
        if (page != null && started) {
            status();
        }
    }

    /** The colours have changed, or the settings. */
    void send(String json) {
        if (page != null && started) {
            page.send(json);
        }
    }

    void toast(String text) {
        send(Json.of(Map.of("do", "toast", "text", text)));
    }

    private void status() {
        boolean files = session.largestFile() > 0;
        String text = !session.isConnected() ? "Not connected" : chat.startsWith("t") ? "Kept on the Shadow server until somebody clears it"
                + (files ? ". Files only for a while, up to " + FilesModule.size(session.largestFile()) : "") : chat.startsWith("p") ? "Encrypted from end to end: only the two of you can read it, not the server"
                : chat.equals(ShadowSession.CHANNEL) && session.isEncrypted() ? "Encrypted with the password of the channel: the server cannot read it"
                : "Through the Shadow server" + (files ? ", which keeps files for a while, up to " + FilesModule.size(session.largestFile()) : "");
        String json = Json.of(Map.of("do", "status", "attach", files, "asks", List.of(), "lock", "", "text", text, "action", ""));
        if (!json.equals(lastStatus)) {
            lastStatus = json;
            page.send(json);
        }
    }

    // ---- messages

    void got(ShadowEvent.Message e) {
        if (!covers(e.chat())) {
            return;
        }
        Message m = message(e.chat(), e.person(), e.isOwn(), e.text(), e.file().orElse(null));
        List<Message> all = chats.computeIfAbsent(m.chat, k -> new ArrayList<>());
        all.add(m);
        if (all.size() > MOST && !m.chat.startsWith("t")) { // the server knows those, so none may be missing in between
            all.remove(0);
        }
        media(m);
        put(m);
    }

    private Message message(String where, ShadowSession.Person by, boolean own, String text, ShadowSession.Shared file) {
        Message m = new Message();
        m.id = "x" + ++number;
        m.chat = where;
        m.own = own;
        m.uid = by.member();
        m.teamSpeak = by.confirmed() ? by.teamSpeak() : "";
        m.name = own ? "You" : ChatModule.name(by.name());
        m.face = session.avatar(by).map(p -> p.toUri().toString()).orElse("");
        m.text = text;
        m.file = file;
        return m;
    }

    private void media(Message m) {
        if (m.file != null) {
            m.kind = Media.kind(m.file.name());
            if (module.loadsAlone(m.kind, m.file.size())) {
                load(m);
            }
        }
    }

    /** From the log of a text channel. */
    void got(ShadowEvent.Log e) {
        List<Message> some = e.posts().stream().map(p -> {
            Message m = message(e.chat(), p.person(), p.own(), p.text(), p.file());
            m.time = p.time();
            return m;
        }).toList();
        List<Message> all = chats.computeIfAbsent(e.chat(), k -> new ArrayList<>());
        if (!e.isOlder()) {
            all.clear();
        }
        all.addAll(0, some);
        if (e.hasMore()) {
            more.add(e.chat());
        } else {
            more.remove(e.chat());
        }
        some.forEach(this::media);
        if (e.chat().equals(chat)) {
            if (e.isOlder()) {
                send(Json.of(Map.of("do", "before", "messages", some.stream().map(this::json).toList(), "more", e.hasMore())));
            } else {
                show();
            }
        }
    }

    private void put(Message m) {
        if (m.chat.equals(chat) && module.isModern()) {
            send(Json.of(Map.of("do", "put", "message", json(m))));
        }
    }

    private Map<String, Object> json(Message m) {
        Map<String, Object> j = new LinkedHashMap<>();
        j.put("id", m.id);
        j.put("own", m.own);
        j.put("uid", m.uid);
        j.put("name", m.name);
        j.put("face", m.face);
        j.put("time", m.time);
        j.put("text", m.text);
        j.put("state", "");
        if (m.file != null) {
            boolean visible = visible(m) && m.shown != null;
            List<List<Object>> acts = new ArrayList<>();
            if (m.part < 0) {
                if (m.kind == Media.Kind.FILE || !m.problem.isEmpty()) {
                    acts.add(m.saved.isEmpty() ? List.of("save", "Download", true) : List.of("folder", "Show in folder", false));
                } else {
                    if (!visible) {
                        acts.add(List.of("show", "Show", true));
                    }
                    acts.add(List.of("save", "Save", false));
                }
            }
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("name", m.file.name());
            f.put("kind", m.kind.word());
            f.put("path", visible ? m.shown.toUri().toString() : "");
            f.put("small", visible ? m.small.toUri().toString() : "");
            f.put("status", FilesModule.size(m.file.size()) + (m.saved.isEmpty() ? "" : ". Saved as " + m.saved) + (m.problem.isEmpty() ? "" : ". " + m.problem));
            f.put("part", m.part);
            f.put("acts", acts);
            j.put("file", f);
        }
        return j;
    }

    private boolean visible(Message m) {
        return m.kind != Media.Kind.FILE && (m.kind == Media.Kind.SOUND || m.wanted || module.showsPictures());
    }

    /** Puts everything anew after the setting for pictures has changed. */
    void again() {
        chats.values().forEach(list -> list.stream().filter(m -> m.file != null).forEach(m -> {
            if (visible(m) && m.shown == null && m.part < 0 && module.loadsAlone(m.kind, m.file.size())) {
                load(m);
            }
            put(m);
        }));
    }

    /** Gets the file, and what the page can show of it. */
    private void load(Message m) {
        fetch(m, () -> {
            if (!visible(m)) {
                return;
            }
            Talks.daemon("chat-media", () -> {
                try {
                    Path ready = Media.show(m.here, m.kind, module.media());
                    Path less = Media.small(ready, m.kind, module.media());
                    module.later(() -> {
                        m.shown = ready;
                        m.small = less;
                        put(m);
                    });
                } catch (IOException | RuntimeException | OutOfMemoryError e) {
                    module.later(() -> {
                        m.problem = "It cannot be shown";
                        put(m);
                    });
                }
            });
        });
    }

    private void fetch(Message m, Runnable then) {
        if (m.here != null) {
            then.run();
            return;
        }
        if (m.part >= 0) {
            return;
        }
        m.part = 0;
        m.problem = "";
        put(m);
        session.fetch(m.file, module.media().resolve("shadow-" + m.id + "-" + m.file.id()), steps(p -> {
            if (m.part >= 0) {
                m.part = p;
                put(m);
            }
        })).whenComplete((path, e) -> module.later(() -> {
            m.part = -1;
            m.here = path;
            m.problem = e == null ? "" : String.valueOf(e.getMessage());
            put(m);
            if (e == null) {
                then.run();
            }
        }));
    }

    /** Only every twentieth part, on the worker. */
    private DoubleConsumer steps(DoubleConsumer to) {
        int[] last = {0};
        return p -> {
            int now = (int) (p * 20);
            if (now != last[0]) {
                last[0] = now;
                module.later(() -> to.accept(p));
            }
        };
    }

    private void act(Message m, String what) {
        switch (what) {
            case "show" -> {
                m.wanted = true;
                load(m);
                put(m);
            }
            case "save" -> fetch(m, () -> {
                try {
                    m.saved = module.files().keep(m.here, m.file.name());
                } catch (IOException e) {
                    toast("It could not be saved in the folder for files.");
                }
                put(m);
            });
            case "folder" -> module.files().reveal(module.files().folder().resolve(m.saved));
            default -> { }
        }
    }

    // ---- what the user sends

    private void share(List<Path> files) {
        String to = chat;
        for (Path f : files) {
            String name = f.getFileName().toString();
            boolean large = Files.isRegularFile(f) && f.toFile().length() > 1_000_000;
            session.share(to, f, steps(p -> {
                if (large) {
                    toast(p < 1 ? "Sending " + name + ", " + Math.round(p * 100) + " %" : name + " is sent");
                }
            })).exceptionally(e -> null); // why is in the chat
        }
    }

    private void gif(Gifs.Link link) {
        String to = chat;
        toast("Getting the GIF from Giphy...");
        module.gif(link, file -> {
            if (!ended && chat.equals(to)) { // never to somebody else, because the tab was changed meanwhile
                send(Json.of(Map.of("do", "sent")));
                share(List.of(file));
            } else {
                toast("Another chat is open now, so the GIF was not sent. It is under GIF.");
            }
        }, () -> toast("This GIF could not be loaded from Giphy."));
    }

    private void fromPage(String message) {
        int cut = message.indexOf('\n');
        String what = cut < 0 ? message : message.substring(0, cut);
        String rest = cut < 0 ? "" : message.substring(cut + 1);
        if (ended) {
            return;
        }
        switch (what) {
            case "start" -> {
                started = true;
                lastStatus = "";
                page.send(module.themeJson());
                page.send(module.optionsJson());
                show();
            }
            case "attach" -> {
                String to = chat;
                module.choose(list -> {
                    if (chat.equals(to)) {
                        share(list);
                    } else {
                        toast("Another chat is open now, so nothing was sent.");
                    }
                });
            }
            case "shadow", "shadow-call" -> {
                String[] p = rest.split("\n", 2);
                messages().stream().filter(m -> p.length == 2 && m.id.equals(p[0])).findFirst().ifPresent(m -> all.follow(p[1], m.teamSpeak, what.equals("shadow-call")));
            }
            case "older" -> session.older(chat);
            case "gifs" -> page.send(module.gifsJson());
            case "gif-link" -> Gifs.link(rest).ifPresentOrElse(this::gif, () -> toast("This is not the link of a GIF. Open one on Giphy and copy its link."));
            case "gif" -> module.knownGif(rest).ifPresent(file -> {
                send(Json.of(Map.of("do", "sent")));
                share(List.of(file));
            });
            case "gif-forget" -> {
                module.forgetGif(rest);
                page.send(module.gifsJson());
            }
            case "say" -> {
                if (rest.codePointCount(0, rest.length()) > 4000) {
                    toast("The server takes 4000 characters. Send it as a file instead.");
                } else {
                    session.say(chat, rest);
                    send(Json.of(Map.of("do", "sent")));
                }
            }
            case "act" -> {
                String[] p = rest.split("\n");
                messages().stream().filter(m -> p.length == 2 && m.id.equals(p[0]) && m.file != null).findFirst().ifPresent(m -> act(m, p[1]));
            }
            default -> module.common(what, rest);
        }
    }
}
