package com.github.ozanaaslan.ts3jbridge.subtitles;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.ozanaaslan.ts3jbridge.api.audio.AudioBlock;
import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import com.github.ozanaaslan.ts3jbridge.api.ui.Bubble;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

class SubtitlesTest {

    private static final Logger LOGGER = new Logger() {
        @Override
        public void log(Level level, String message, Object... args) {
            System.out.println(level + " " + message + " " + Arrays.toString(args));
        }

        @Override
        public String name() {
            return "test";
        }
    };

    /** "Recognizes" how many blocks of sound it got. */
    private static final class Counting implements Engine {
        private final List<String> log;

        Counting(List<String> log) {
            this.log = log;
        }

        @Override
        public Phrase phrase() {
            return new Phrase() {
                private int samples;

                @Override
                public void add(float[] more) {
                    samples += more.length;
                }

                @Override
                public String soFar() {
                    return samples / 320 + "...";
                }

                @Override
                public String finish() {
                    String all = samples / 320 + ".";
                    samples = 0;
                    return all;
                }

                @Override
                public void close() {
                    log.add("phrase closed");
                }
            };
        }

        @Override
        public void close() {
            log.add("engine closed");
        }
    }

    private static AudioBlock block(int level) {
        short[] samples = new short[960];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (short) (i / 20 % 2 == 0 ? level : -level);
        }
        return new AudioBlock(samples, 1);
    }

    private static void until(BooleanSupplier done) throws InterruptedException {
        long end = System.nanoTime() + 5_000_000_000L;
        while (!done.getAsBoolean() && System.nanoTime() < end) {
            Thread.sleep(5);
        }
        assertTrue(done.getAsBoolean());
    }

    @Test
    void phraseEndsWithAPauseAndSilenceIsNotRecognized() throws Exception {
        List<String> texts = new CopyOnWriteArrayList<>();
        List<String> log = new CopyOnWriteArrayList<>();
        Speech<String> speech = new Speech<>(() -> new Counting(log), (who, text, last) -> texts.add(who + " " + text), LOGGER);
        until(speech::ready);
        for (int i = 0; i < 20; i++) {
            speech.hear("Anna", block(20));
        }
        for (int i = 0; i < 10; i++) {
            speech.hear("Anna", block(6000));
            speech.hear("Ben", block(6000));
        }
        until(() -> texts.contains("Anna 11.") && texts.contains("Ben 10.")); // Anna: with the quiet block before
        assertTrue(texts.stream().noneMatch(t -> t.startsWith("Anna 2")), texts.toString());

        List<String> second = new CopyOnWriteArrayList<>();
        speech.use(() -> new Counting(second)); // another engine
        until(() -> log.contains("engine closed"));
        assertEquals(List.of("phrase closed", "phrase closed", "engine closed"), log);
        speech.stop();
        assertEquals(List.of("engine closed"), second);
    }

    @Test
    void missingModelIsReportedAndDoesNoHarm() throws Exception {
        Speech<String> speech = new Speech<>(() -> EngineChoice.VOSK.load(java.nio.file.Path.of("nowhere"), EngineChoice.Language.GERMAN),
                (who, text, last) -> { }, LOGGER);
        Thread.sleep(200);
        speech.hear("Anna", block(6000));
        speech.stop();
    }

    @Test
    void soundIsConvertedToOneChannel() {
        short[] stereo = new short[6 * 2];
        Arrays.fill(stereo, 0, 6, (short) 16384);
        assertArrayEquals(new float[] {0.5f, 0}, Speech.convert(new AudioBlock(stereo, 2)));
    }

    @Test
    void answersOfTheEngines() {
        assertEquals("grüße \"an\" alle", Vosk.text("{\n  \"text\" : \"grüße \\\"an\\\" alle\"\n}"));
        assertEquals("", Vosk.text("{\"partial\" : \"\"}"));
        assertEquals("Hallo.", Whisper.clean(" [Musik] Hallo. (lacht)"));
        assertEquals("", Whisper.clean(" Untertitel der Amara.org-Community"));
        assertEquals("", Whisper.clean(" ..."));
    }

    @Test
    void captionStaysAMomentAndLongOnesShowTheEnd() {
        List<String> seen = new ArrayList<>();
        Captions<String> captions = new Captions<>(who -> new Bubble() {
            @Override
            public Bubble setText(String text) {
                seen.add(text);
                return this;
            }

            @Override
            public void remove() {
                seen.add("gone");
            }
        });
        captions.text("Anna", "hello", false);
        captions.text("Anna", "hello you", true);
        captions.tidy();
        assertEquals(List.of("hello", "hello you"), seen);
        captions.text("Anna", "", true);
        assertEquals("gone", seen.get(2));
        String end = Captions.end("word ".repeat(60) + "last");
        assertTrue(end.startsWith("… word") && end.endsWith("last") && end.length() <= Captions.LONGEST + 2, end);
    }
}
