package com.github.ozanaaslan.ts3jbridge.files;

import com.github.ozanaaslan.ts3jbridge.api.client.Client;
import com.github.ozanaaslan.ts3jbridge.api.client.Server;
import com.github.ozanaaslan.ts3jbridge.api.event.Subscription;
import com.github.ozanaaslan.ts3jbridge.api.module.Module;
import com.github.ozanaaslan.ts3jbridge.api.settings.Setting;
import com.github.ozanaaslan.ts3jbridge.api.ui.Panel;
import com.github.ozanaaslan.ts3jbridge.api.util.Places;
import com.github.ozanaaslan.ts3jbridge.api.widget.Element;
import com.github.ozanaaslan.ts3jbridge.direct.DirectModule;
import com.github.ozanaaslan.ts3jbridge.direct.Line;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.awt.EventQueue;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Sends files directly to one person. Other modules can name this one in "depends", offer files with a purpose of
 * their own, and show the offers with that purpose themselves.
 */
public final class FilesModule extends Module {

    private static final String KIND = "file";

    private DirectModule direct;
    private Transfers transfers;
    private Setting<String> folder;
    private volatile FilesPanel panel;
    private Panel window; // Swing thread

    @Override
    public void onEnable() {
        direct = context().modules().instance("direct", DirectModule.class).orElseThrow();
        folder = settings().text("folder", "Save files in", Places.downloads().toString());
        Setting<Integer> limit = settings().number("limit", "Upload limit in KB per second", 0, 0, 1_000_000).help("0 means no limit. Set one if others hear you badly while you send.");
        transfers = new Transfers(new TeamSpeakWorld(), logger(), Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "files");
            t.setDaemon(true);
            return t;
        }));
        transfers.limit = limit.get() * 1000L;
        limit.onChange(v -> transfers.limit = v * 1000L);
        transfers.onOffer("", t -> open());
        transfers.onChange(t -> {
            FilesPanel p = panel;
            if (p != null) {
                p.refresh();
            }
        });
        peers().onMessage((from, text) -> transfers.received(DirectModule.person(from), text));
        transfers.restore(store().get("open", List.of()));
        hooks().clientMenu("Send files...", this::choose);
        hooks().hotkey("open", "Send Files: open", this::open);
        ui().pluginsMenu().addAction("Send files...", this::open);
        widgets().add("files", "Files", server -> draw()).updateEvery(1);
    }

    @Override
    public void onDisable() {
        if (transfers != null) {
            transfers.close();
        }
    }

    // ---- for other modules

    /**
     * Offers a file to somebody on a server of the user. They have to accept. Note that they could see the user's
     * IP address then.
     *
     * @param purpose short, lower case letters; the module that called {@link #onOffer} with it shows the offer. Without
     *                such a module there it looks like any other file.
     * @param note for that module, at most about 500 characters
     */
    public Transfer offer(Client to, Path file, String purpose, String note) throws IOException {
        if (!purpose.matches("[a-z-]{0,20}")) {
            throw new IllegalArgumentException("purpose: " + purpose);
        }
        return transfers.offer(DirectModule.person(to), file, purpose, note);
    }

    /** Offers with this purpose go to the handler instead of the window of this module. */
    public Subscription onOffer(String purpose, Consumer<Transfer> handler) {
        transfers.onOffer(purpose, handler);
        return () -> transfers.onOffer(purpose, null);
    }

    /** Runs after every change of any transfer, and once a second while it runs. Be quick. */
    public Subscription onChange(Consumer<Transfer> handler) {
        return transfers.onChange(handler)::run;
    }

    /** Where the user wants received files. */
    public Path folder() {
        try {
            Path chosen = Path.of(folder.get().strip()).toAbsolutePath();
            if (Places.keeps(chosen)) {
                return chosen;
            }
            logger().warn("The Flatpak of TeamSpeak may not use the folder for files, so they go to the folder of the module");
            return dataFolder().resolve("received");
        } catch (InvalidPathException e) {
            return dataFolder().resolve("received");
        }
    }

    /** Copies a file there, never over another one. Returns its new name. */
    public String keep(Path file, String name) throws IOException {
        Files.createDirectories(folder());
        Path target = Names.free(folder().resolve(Names.safe(name)));
        Files.copy(file, target);
        Names.markAsForeign(target);
        return target.getFileName().toString();
    }

    /** Such as "1.5 MB". */
    public static String size(long bytes) {
        return Names.size(bytes);
    }

    /** Such as "2 min 5 s". */
    public static String time(double seconds) {
        return Names.time(seconds);
    }

    // ---- the window

    /** Opens the window with all transfers. */
    public void open() {
        EventQueue.invokeLater(this::window);
    }

    private void window() {
        if (window == null) {
            panel = new FilesPanel(new FilesPanel.Actions() {
                @Override
                public List<Transfer> list() {
                    return transfers.list();
                }

                @Override
                public Path folder() {
                    return FilesModule.this.folder();
                }

                @Override
                public List<Receiver> receivers() {
                    return FilesModule.this.receivers();
                }

                @Override
                public void send(Receiver to, List<Path> files) {
                    FilesModule.this.send(to.client(), files);
                }

                @Override
                public void clear() {
                    transfers.clear();
                }

                @Override
                public void reveal(Path file) {
                    FilesModule.this.reveal(file);
                }
            });
            FilesPanel p = panel;
            window = ui().window("Files", 480, 420, () -> p);
            window.onClosed(() -> {
                window.remove();
                window = null;
                panel = null;
            });
        }
        window.show();
        panel.refresh();
    }

    private void choose(Client to) {
        if (to.isSelf()) {
            show("Choose somebody else to send files to.");
            return;
        }
        FilesPanel.Actions.Receiver receiver = new FilesPanel.Actions.Receiver(to, to.nickname());
        EventQueue.invokeLater(() -> {
            window();
            panel.choose(receiver);
        });
    }

    private List<FilesPanel.Actions.Receiver> receivers() {
        List<FilesPanel.Actions.Receiver> all = new ArrayList<>();
        try {
            teamSpeak().servers().current().filter(Server::isConnected).ifPresent(s -> s.currentChannel().clients().stream()
                    .filter(c -> !c.isSelf() && !c.isServerQuery()).forEach(c -> all.add(new FilesPanel.Actions.Receiver(c, c.nickname()))));
        } catch (RuntimeException e) {
            logger().debug("No people to choose from: {}", e.toString());
        }
        return all;
    }

    private void send(Client to, List<Path> files) {
        for (Path f : files) {
            try {
                offer(to, f, "", "");
            } catch (IOException e) {
                show(Files.isDirectory(f) ? "Folders cannot be sent. Pack " + f.getFileName() + " into a ZIP file first." : e.getMessage());
            } catch (RuntimeException e) {
                show("This person is not here any more.");
                return;
            }
        }
    }

    /** Shows it in its folder, without opening it. */
    public void reveal(Path file) {
        Thread t = new Thread(() -> {
            try {
                if (System.getProperty("os.name").startsWith("Windows") && Files.exists(file)) {
                    new ProcessBuilder("explorer.exe", "/select,\"" + file + "\"").start();
                } else {
                    java.awt.Desktop.getDesktop().open(file.getParent().toFile());
                }
            } catch (IOException | RuntimeException e) {
                logger().warn("Cannot open the folder: {}", e.toString());
            }
        }, "files-reveal");
        t.setDaemon(true);
        t.start();
    }

    private Element draw() {
        List<Transfer> open = transfers.list().stream().filter(t -> !t.state().isOver()).toList();
        List<Element> all = new ArrayList<>();
        for (Transfer t : open.stream().limit(3).toList()) {
            all.add(Element.bar(FilesPanel.shorten(t.name(), 26), t.size() == 0 ? 0 : (double) t.done() / t.size()));
            all.add(Element.small(FilesPanel.status(t)));
        }
        if (open.isEmpty()) {
            all.add(Element.small("No files on their way"));
        } else if (open.size() > 3) {
            all.add(Element.small("and " + (open.size() - 3) + " more"));
        }
        all.add(Element.button("Files...", this::open));
        return Element.column(all.toArray(Element[]::new));
    }

    private final class TeamSpeakWorld implements Transfers.World {
        @Override
        public Optional<Person> find(String uid) {
            return direct.find(uid);
        }

        @Override
        public void tell(Person to, String text) {
            try {
                peers().sendTo(teamSpeak().servers().get(to.server()).client(to.id()), text).onError(e -> logger().debug("Could not tell {}: {}", to.name(), e.getMessage()));
            } catch (RuntimeException e) {
                logger().debug("Could not tell {}: {}", to.name(), e.toString());
            }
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

        @Override
        public void keep(List<String> lines) {
            store().set("open", lines);
        }
    }
}
