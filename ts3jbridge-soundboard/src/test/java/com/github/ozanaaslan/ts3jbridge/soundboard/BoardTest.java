package com.github.ozanaaslan.ts3jbridge.soundboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.ozanaaslan.ts3jbridge.api.audio.AudioClip;
import com.github.ozanaaslan.ts3jbridge.api.store.Store;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BoardTest {

    @TempDir
    Path dir;

    private final Map<String, Object> saved = new HashMap<>();
    private final Store store = (Store) Proxy.newProxyInstance(Store.class.getClassLoader(), new Class<?>[] {Store.class}, (p, m, a) -> switch (m.getName()) {
        case "get" -> saved.getOrDefault(a[0], a[1]);
        case "set" -> saved.put((String) a[0], a[1]);
        case "remove" -> saved.remove(a[0]);
        case "keys" -> Set.copyOf(saved.keySet());
        default -> throw new UnsupportedOperationException(m.getName());
    });

    private Board board() {
        return new Board(store, dir.resolve("sounds"));
    }

    /** One second at 24 kHz mono. */
    private Path wav(String name) throws IOException {
        Path file = dir.resolve(name);
        byte[] bytes = new byte[48_000];
        for (int i = 0; i < 24_000; i++) {
            int s = (int) (Math.sin(2 * Math.PI * 300 * i / 24_000) * 10_000);
            bytes[i * 2] = (byte) s;
            bytes[i * 2 + 1] = (byte) (s >> 8);
        }
        AudioSystem.write(new AudioInputStream(new ByteArrayInputStream(bytes), new AudioFormat(24_000, 16, 1, true, false), 24_000),
                AudioFileFormat.Type.WAVE, file.toFile());
        return file;
    }

    private static int loudest(AudioClip c) {
        int max = 0;
        for (int f = 0; f < c.frames(); f++) {
            max = Math.max(max, Math.abs(c.sample(f, 0, 2)));
        }
        return max;
    }

    @Test
    void soundsSurviveARestartAndTheLossOfTheOriginal() throws Exception {
        Board b = board();
        assertTrue(b.isNew());
        Path horn = wav("horn.wav");
        b.add(horn);
        b.add(horn); // the same file twice gets two copies
        Files.delete(horn);
        b.change("2", s -> new BoardSound(s.id(), s.file(), "Quiet", 50, 0.25, 0.5));
        b.move("2", -1);
        b.move("2", -1); // already first

        Board again = board();
        assertFalse(again.isNew());
        assertEquals(List.of("Quiet", "horn"), again.sounds().stream().map(BoardSound::name).toList());
        AudioClip quiet = again.clip(again.sounds().get(0));
        assertEquals(0.25, quiet.seconds(), 0.001);
        assertEquals(5_000, loudest(quiet), 100);
        assertEquals(1, again.clip(again.sounds().get(1)).seconds(), 0.01);
    }

    @Test
    void removingDeletesOnlyTheCopyAndNeverReusesTheNumber() throws Exception {
        Board b = board();
        Path horn = wav("horn.wav");
        BoardSound first = b.add(horn);
        b.remove(first);
        assertTrue(Files.exists(horn));
        assertFalse(Files.exists(dir.resolve("sounds/horn.wav")));
        assertEquals("2", b.add(horn).id()); // a hotkey of the old one must not play this
    }

    @Test
    void refusesWhatIsNoSound() throws Exception {
        Board b = board();
        assertThrows(IOException.class, () -> b.add(Files.writeString(dir.resolve("a.txt"), "x")));
        assertThrows(IOException.class, () -> b.add(Files.writeString(dir.resolve("a.wav"), "not a sound")));
        assertThrows(IOException.class, () -> b.add(Files.writeString(dir.resolve("a.mp3"), "not a sound")));
        assertThrows(IOException.class, () -> b.add(Files.write(dir.resolve("b.mp3"), new byte[0])));
        assertThrows(IOException.class, () -> b.add(dir.resolve("missing.mp3")));
        assertEquals(0, b.sounds().size());
    }

    @Test
    void readsMp3() throws Exception {
        ByteArrayOutputStream mp3 = new ByteArrayOutputStream();
        for (int i = 0; i < 100; i++) { // silent frames: MPEG 1 layer 3, 128 kbit/s, 44.1 kHz, stereo
            byte[] frame = new byte[417];
            frame[0] = (byte) 0xFF;
            frame[1] = (byte) 0xFB;
            frame[2] = (byte) 0x90;
            mp3.write(frame);
        }
        AudioClip clip = SoundFile.load(Files.write(dir.resolve("silence.MP3"), mp3.toByteArray()));
        assertEquals(100 * 1152 / 44_100.0, clip.seconds(), 0.06);
        assertEquals(0, loudest(clip));
    }

    @Test
    void takesOverRpSoundboard() throws Exception {
        String missing = "C:/gone/plugins/rp_soundboard/kept.wav";
        Files.createDirectories(dir.resolve("sounds"));
        Files.move(wav("kept.wav"), dir.resolve("sounds/kept.wav")); // saved before the old plugin was deleted
        String horn = wav("horn.wav").toString().replace('\\', '/');
        List<RpSoundboard.Entry> entries = RpSoundboard.read(List.of(
                "[General]", "volumeLocal=50", "[files]",
                "2\\path=" + missing, "2\\volume=-6", "2\\cropEnabled=false", "2\\cropStartValue=1", "2\\cropStartUnit=1",
                "1\\path=" + horn, "1\\customText=\"Ho\\xf6rn, loud\"", "1\\cropEnabled=true",
                "1\\cropStartValue=303", "1\\cropStartUnit=0", "1\\cropStopAfterAt=0", "1\\cropStopValue=500", "1\\cropStopUnit=0", "size=3",
                "3\\path=C:/gone/other.mp3",
                "[files2]", "1\\path=" + horn, "1\\customText=again"));
        Board b = board();
        assertEquals(1, b.importFrom(entries).size());
        List<BoardSound> s = b.sounds();
        assertEquals(2, s.size());
        assertEquals(new BoardSound("1", "horn.wav", "Ho\u00f6rn, loud", 100, 0.303, 0.803), s.get(0));
        assertEquals(new BoardSound("2", "kept.wav", "kept", 50, 0, 0), s.get(1));
        assertFalse(board().isNew());
    }

    @Test
    void theLookOfASoundIsSavedAndOldBoardsAreMeasuredLater() throws Exception {
        Board b = board();
        BoardSound horn = b.add(wav("horn.wav"));
        b.change("1", s -> new BoardSound(s.id(), s.file(), s.name(), 100, 0, 0, 3));
        Board again = board();
        assertEquals(3, again.sounds().get(0).color());
        assertEquals(1, again.wave("1").seconds(), 0.01);
        for (float bar : again.wave("1").bars(0.2, 0.7, 20)) {
            assertEquals(1, bar, 0.1); // an even tone
        }

        saved.remove("wave.1");
        saved.put("sound.1", List.of("horn.wav", "horn", "100", "0.0", "0.0")); // as the first version saved it
        Board old = board();
        assertEquals(0, old.sounds().get(0).color());
        assertEquals(null, old.wave("1"));
        old.measure(horn);
        assertEquals(1, old.wave("1").seconds(), 0.01);
        old.remove(horn);
        assertEquals(Set.of("next", "order"), saved.keySet());
    }

    @Test
    void anEmptyImportIsNotRepeated() {
        board().importFrom(List.of());
        assertFalse(board().isNew());
    }

    @Test
    void damagedEntriesAreLeftOut() {
        saved.put("order", List.of("1", "2"));
        saved.put("sound.1", List.of("a.mp3", "a", "loud"));
        assertEquals(0, board().sounds().size());
    }
}
