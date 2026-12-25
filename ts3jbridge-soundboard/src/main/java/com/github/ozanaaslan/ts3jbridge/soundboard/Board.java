package com.github.ozanaaslan.ts3jbridge.soundboard;

import com.github.ozanaaslan.ts3jbridge.api.audio.AudioClip;
import com.github.ozanaaslan.ts3jbridge.api.store.Store;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * The sounds, in the order of the buttons. Every file is copied into the board's own folder, so that
 * nothing breaks when the original is moved. Any thread may use it.
 */
final class Board {

    private static final String ORDER = "order";
    private static final String NEXT = "next";

    private final Store store;
    private final Path folder;
    private final List<BoardSound> sounds = new ArrayList<>();
    private final Map<String, Wave> waves = new ConcurrentHashMap<>();
    private String cachedFile;
    private AudioClip cached;

    Board(Store store, Path folder) {
        this.store = store;
        this.folder = folder;
        for (String id : store.get(ORDER, List.of())) {
            BoardSound s = BoardSound.restore(id, store.get("sound." + id, List.of()));
            if (s != null) {
                sounds.add(s);
                Wave wave = Wave.restore(store.get("wave." + id, List.of()));
                if (wave != null) {
                    waves.put(id, wave);
                }
            }
        }
    }

    /** Whether this board has never been saved. */
    boolean isNew() {
        return !store.keys().contains(ORDER);
    }

    synchronized List<BoardSound> sounds() {
        return List.copyOf(sounds);
    }

    /** Copies the file and adds a button for it. Fails if it is not a sound we can play. */
    BoardSound add(Path source) throws IOException {
        return add(source, new BoardSound("", "", RpSoundboard.nameOf(source), 100, 0, 0));
    }

    private BoardSound add(Path source, BoardSound as) throws IOException {
        if (!SoundFile.isSound(source)) {
            throw new IOException(source.getFileName() + " is not an MP3 or WAV file");
        }
        Wave wave = Wave.of(SoundFile.load(source));
        synchronized (this) {
            Files.createDirectories(folder);
            Path target = folder.resolve(source.getFileName().toString());
            if (!source.toAbsolutePath().normalize().equals(target.toAbsolutePath().normalize())) {
                String name = target.getFileName().toString();
                int dot = name.lastIndexOf('.');
                for (int i = 2; Files.exists(target); i++) {
                    target = folder.resolve(name.substring(0, dot) + " (" + i + ")" + name.substring(dot));
                }
                Files.copy(source, target);
            }
            int number = store.get(NEXT, 1);
            store.set(NEXT, number + 1);
            BoardSound added = new BoardSound(String.valueOf(number), target.getFileName().toString(), as.name(), as.volume(), as.from(), as.to());
            sounds.add(added);
            store.set("sound." + added.id(), added.save());
            keep(added.id(), wave);
            saveOrder();
            return added;
        }
    }

    /**
     * Takes over the sounds of RP Soundboard. A file that is gone may already lie in our folder.
     *
     * @return what could not be taken over
     */
    List<String> importFrom(List<RpSoundboard.Entry> entries) {
        List<String> problems = new ArrayList<>();
        for (RpSoundboard.Entry e : entries) {
            Path source = Files.isRegularFile(e.source()) ? e.source() : folder.resolve(e.source().getFileName().toString());
            try {
                add(source, e.sound());
            } catch (IOException | RuntimeException problem) {
                problems.add(Files.exists(source) ? problem.getMessage() : e.source() + " does not exist");
            }
        }
        synchronized (this) {
            saveOrder(); // even if there was nothing: do not try again
        }
        return problems;
    }

    /** @return the changed sound, or null if it is gone */
    synchronized BoardSound change(String id, UnaryOperator<BoardSound> change) {
        for (int i = 0; i < sounds.size(); i++) {
            if (sounds.get(i).id().equals(id)) {
                BoardSound changed = change.apply(sounds.get(i));
                sounds.set(i, changed);
                store.set("sound." + id, changed.save());
                return changed;
            }
        }
        return null;
    }

    /** Swaps a sound with its neighbour. */
    synchronized void move(String id, int by) {
        for (int i = 0; i < sounds.size(); i++) {
            if (sounds.get(i).id().equals(id)) {
                if (i + by >= 0 && i + by < sounds.size()) {
                    Collections.swap(sounds, i, i + by);
                    saveOrder();
                }
                return;
            }
        }
    }

    /** Takes the button away and deletes the board's copy of the file, never the original. */
    synchronized void remove(BoardSound sound) throws IOException {
        if (sounds.removeIf(s -> s.id().equals(sound.id()))) {
            saveOrder();
            store.remove("sound." + sound.id());
            store.remove("wave." + sound.id());
            waves.remove(sound.id());
            if (sounds.stream().noneMatch(s -> s.file().equals(sound.file()))) {
                Files.deleteIfExists(folder.resolve(sound.file()));
            }
        }
    }

    /** What the sound looks like, or null if its file has not been measured yet. Never waits. */
    Wave wave(String id) {
        return waves.get(id);
    }

    /** Measures a sound of a board that was saved without its look. */
    void measure(BoardSound sound) throws IOException {
        if (!waves.containsKey(sound.id())) {
            Wave wave = Wave.of(SoundFile.load(folder.resolve(sound.file())));
            synchronized (this) {
                if (sounds.stream().anyMatch(s -> s.id().equals(sound.id()))) {
                    keep(sound.id(), wave);
                }
            }
        }
    }

    private void keep(String id, Wave wave) {
        waves.put(id, wave);
        store.set("wave." + id, wave.save());
    }

    /** The sound as it is to be played. Reads the file unless it was the last one: long sounds need much memory. */
    synchronized AudioClip clip(BoardSound sound) throws IOException {
        if (!sound.file().equals(cachedFile)) {
            cached = null;
            cached = SoundFile.load(folder.resolve(sound.file()));
            cachedFile = sound.file();
        }
        return cached.cut(sound.from(), sound.to() == 0 ? cached.seconds() : sound.to()).volume(sound.volume() / 100.0);
    }

    private void saveOrder() {
        store.set(ORDER, sounds.stream().map(BoardSound::id).toList());
    }
}
