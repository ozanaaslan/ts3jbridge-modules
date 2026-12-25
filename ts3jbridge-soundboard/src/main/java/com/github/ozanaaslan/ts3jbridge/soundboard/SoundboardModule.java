package com.github.ozanaaslan.ts3jbridge.soundboard;

import com.github.ozanaaslan.ts3jbridge.api.audio.AudioClip;
import com.github.ozanaaslan.ts3jbridge.api.audio.Sound;
import com.github.ozanaaslan.ts3jbridge.api.client.Server;
import com.github.ozanaaslan.ts3jbridge.api.event.Subscription;
import com.github.ozanaaslan.ts3jbridge.api.module.Module;
import com.github.ozanaaslan.ts3jbridge.api.settings.Setting;
import com.github.ozanaaslan.ts3jbridge.api.ui.Panel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.UnaryOperator;
import javax.swing.SwingUtilities;

/** Buttons that play sounds into your microphone. */
public final class SoundboardModule extends Module implements BoardPanel.Control {

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "soundboard");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, Subscription> hotkeys = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicBoolean measuring = new java.util.concurrent.atomic.AtomicBoolean();
    private Board board;
    private Setting<Integer> forOthers;
    private Setting<Integer> forMe;
    private Panel window;
    private volatile BoardPanel panel;
    private volatile String status = "";
    private volatile Now now;

    private volatile ShadowSounds shadow; // null without that module
    private volatile boolean shared; // the window shows the sounds of a Shadow server

    /** @param playing says whether it still does */
    private record Now(String id, java.util.function.BooleanSupplier playing, Runnable stop, long start, double seconds) {}

    @Override
    public void onEnable() {
        forOthers = settings().number("others", "Volume for others (%)", 50, 0, 100);
        forMe = settings().number("me", "Volume for me (%)", 50, 0, 100).help("0: you do not hear the sounds yourself");
        board = new Board(store(), dataFolder().resolve("sounds"));
        if (board.isNew()) {
            takeOverOldBoard();
        }
        // Here and not on the worker: TeamSpeak asks for hotkeys only while it starts.
        board.sounds().forEach(this::offerHotkey);
        hooks().hotkey("stop", "Soundboard: stop", this::stop);
        hooks().hotkey("open", "Soundboard: open", this::open);
        if (context().modules().find("shadow").flatMap(com.github.ozanaaslan.ts3jbridge.api.module.ModuleInfo::instance).isPresent()) {
            shadow = new ShadowSounds(this);
        }
        ui().addToolBarButton("Soundboard", "Play sounds to everybody in your channel", this::open);
        logger().info("{} sound(s) on the board", board.sounds().size());
    }

    @Override
    public void onDisable() {
        worker.shutdownNow();
        if (shadow != null) {
            shadow.close();
        }
    }

    private void takeOverOldBoard() {
        try {
            Path old = Path.of(teamSpeak().sdk().getConfigPath(), "rp_soundboard.ini");
            if (Files.isRegularFile(old)) {
                List<String> problems = board.importFrom(RpSoundboard.read(Files.readAllLines(old)));
                logger().info("Took over {} sound(s) from RP Soundboard", board.sounds().size());
                problems.forEach(p -> logger().warn("Not taken over: {}", p));
            }
        } catch (IOException | RuntimeException e) {
            logger().warn("The sounds of RP Soundboard could not be read", e);
        }
    }

    private void offerHotkey(BoardSound sound) {
        Subscription old = hotkeys.remove(sound.id()); // the name may be new
        if (old != null) {
            old.unsubscribe();
        }
        hotkeys.put(sound.id(), hooks().hotkey("play" + sound.id(), "Soundboard: " + sound.name(), () -> play(sound.id())));
    }

    private synchronized void open() {
        if (window == null) {
            window = ui().window("Soundboard", 640, 420, () -> panel = new BoardPanel(this));
            for (BoardSound sound : board.sounds()) {
                if (board.wave(sound.id()) == null) {
                    work(() -> { // each one by itself: a click in between does not wait long
                        board.measure(sound);
                        refresh();
                    });
                }
            }
        } else {
            window.show();
        }
    }

    // ---- what the window needs

    @Override
    public String server() {
        ShadowSounds s = shadow;
        return s == null ? "" : s.name();
    }

    @Override
    public boolean isShared() {
        return shared && !server().isEmpty();
    }

    @Override
    public void share(boolean value) {
        shared = value;
        say("");
    }

    @Override
    public boolean mayEdit() {
        return !isShared() || shadow.mayEdit();
    }

    @Override
    public boolean mayPublish() {
        return !server().isEmpty() && shadow.mayEdit();
    }

    @Override
    public void publish(BoardSound sound) {
        work(() -> {
            say("Sending \"" + sound.name() + "\"...");
            shadow.add(sound.name(), board.clip(sound));
            say("\"" + sound.name() + "\" is on the server now");
        });
    }

    @Override
    public void rename(BoardSound sound, String name) {
        shadow.rename(sound.id(), name);
    }

    @Override
    public List<BoardSound> sounds() {
        return isShared() ? shadow.sounds() : board.sounds();
    }

    @Override
    public Wave wave(String id) {
        return isShared() ? shadow.wave(id) : board.wave(id);
    }

    /** From the window. */
    @Override
    public void press(String id) {
        if (!isShared()) {
            play(id);
            return;
        }
        work(() -> {
            silence();
            shadow.play(id);
            long end = System.nanoTime() + (long) (shadow.seconds(id) * 1e9);
            now = new Now(id, () -> System.nanoTime() < end, shadow::stop, System.nanoTime(), shadow.seconds(id));
            say("");
        });
    }

    @Override
    public void play(String id) {
        work(() -> {
            BoardSound sound = board.sounds().stream().filter(s -> s.id().equals(id)).findFirst().orElse(null);
            if (sound != null) {
                start(sound, true);
            }
        });
    }

    @Override
    public void tryOut(BoardSound sound) {
        work(() -> start(sound, false));
    }

    private void start(BoardSound sound, boolean others) throws IOException {
        silence();
        if (shadow != null && shadow.isHere()) {
            AudioClip clip = board.clip(sound);
            var playing = shadow.play(clip, others ? forOthers.get() / 100.0 : 0, (others ? forMe.get() : Math.max(forMe.get(), 20)) / 100.0);
            now = new Now(sound.id(), () -> playing.stream().anyMatch(p -> p.isPlaying()), () -> playing.forEach(p -> p.stop()), System.nanoTime(), clip.seconds());
            say(others && shadow.isMuted() ? "Your microphone is muted: others cannot hear this" : "");
            return;
        }
        Server server = teamSpeak().servers().current().filter(Server::isConnected).orElse(null);
        if (server == null) {
            logger().debug("Not playing {}: not connected", sound.id());
            say("Connect to a server first");
            return;
        }
        long before = System.nanoTime();
        AudioClip clip = board.clip(sound);
        logger().debug("Sound {} loaded in {} ms", sound.id(), (System.nanoTime() - before) / 1_000_000);
        List<Sound> playing = new ArrayList<>();
        int mine = others ? forMe.get() : Math.max(forMe.get(), 20);
        if (mine > 0) {
            playing.add(audio().play(server, clip.volume(mine / 100.0)));
        }
        if (others) {
            playing.add(audio().speak(server, clip.volume(forOthers.get() / 100.0)));
        }
        now = new Now(sound.id(), () -> playing.stream().anyMatch(Sound::isPlaying), () -> playing.forEach(Sound::stop), System.nanoTime(), clip.seconds());
        logger().info("Playing sound {}: {} s, for me {} %, for others {} %", sound.id(), Math.round(clip.seconds() * 10) / 10.0, mine, others ? forOthers.get() : 0);
        say(others && server.self().isMicrophoneMuted() ? "Your microphone is muted: others cannot hear this" : "");
    }

    @Override
    public void stop() {
        work(this::silence);
    }

    private void silence() {
        Now n = now;
        now = null;
        if (n != null) {
            if (n.playing().getAsBoolean()) {
                logger().debug("Stopped sound {}", n.id());
                n.stop().run();
            }
        }
    }

    @Override
    public double progress(String id) {
        Now n = now;
        if (n == null || !n.id().equals(id) || !n.playing().getAsBoolean()) {
            return -1;
        }
        return Math.min(1, (System.nanoTime() - n.start()) / 1e9 / n.seconds());
    }

    @Override
    public void add(List<Path> files) {
        if (isShared()) {
            work(() -> {
                for (Path file : files) {
                    if (!SoundFile.isSound(file)) {
                        throw new IOException(file.getFileName() + " is not an MP3 or WAV file");
                    }
                    shadow.add(RpSoundboard.nameOf(file), SoundFile.load(file));
                }
                say(files.size() == 1 ? "1 sound added for everybody" : files.size() + " sounds added for everybody");
            });
            return;
        }
        work(() -> {
            List<String> problems = new ArrayList<>();
            int added = 0;
            for (Path file : files) {
                try {
                    offerHotkey(board.add(file));
                    added++;
                } catch (IOException e) {
                    logger().warn("Could not add {}", file, e);
                    problems.add(e.getMessage());
                }
            }
            logger().info("Added {} of {} file(s)", added, files.size());
            say(problems.isEmpty() ? added + (added == 1 ? " sound added" : " sounds added") : String.join("; ", problems));
        });
    }

    @Override
    public void change(String id, UnaryOperator<BoardSound> change) {
        work(() -> {
            BoardSound changed = board.change(id, change);
            if (changed != null) {
                offerHotkey(changed);
            }
            refresh();
        });
    }

    @Override
    public void move(String id, int by) {
        work(() -> {
            board.move(id, by);
            refresh();
        });
    }

    @Override
    public void remove(BoardSound sound) {
        if (isShared()) {
            shadow.remove(sound.id());
            return;
        }
        work(() -> {
            Now n = now;
            if (n != null && n.id().equals(sound.id())) {
                silence();
            }
            Subscription hotkey = hotkeys.remove(sound.id());
            if (hotkey != null) {
                hotkey.unsubscribe();
            }
            board.remove(sound);
            logger().info("Removed sound {}", sound.id());
            say("");
        });
    }

    @Override
    public Setting<Integer> volumeForOthers() {
        return forOthers;
    }

    @Override
    public Setting<Integer> volumeForMe() {
        return forMe;
    }

    @Override
    public String status() {
        return status;
    }

    private interface Task {
        void run() throws Exception;
    }

    /** Files and sounds are handled one after another, away from TeamSpeak's and the window's threads. */
    private void work(Task task) {
        if (worker.isShutdown()) {
            return;
        }
        worker.execute(() -> {
            try {
                task.run();
            } catch (Exception | OutOfMemoryError e) {
                logger().warn("Soundboard", e);
                say(e instanceof IOException && e.getMessage() != null ? e.getMessage() : "That did not work, see the log");
            }
        });
    }

    private void say(String text) {
        status = text;
        refresh();
    }

    void refresh() {
        BoardPanel p = panel;
        if (p != null) {
            if (isShared() && shadow.sounds().stream().anyMatch(s -> shadow.wave(s.id()) == null) && measuring.compareAndSet(false, true)) {
                work(() -> {
                    try {
                        shadow.measure();
                    } finally {
                        measuring.set(false);
                    }
                });
            }
            SwingUtilities.invokeLater(p::refresh);
        }
    }
}
