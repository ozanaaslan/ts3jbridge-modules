package com.github.ozanaaslan.ts3jbridge.subtitles;

import io.github.givimad.whisperjni.WhisperContext;
import io.github.givimad.whisperjni.WhisperFullParams;
import io.github.givimad.whisperjni.WhisperJNI;
import io.github.givimad.whisperjni.WhisperSamplingStrategy;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;

/** More precise and with punctuation, but it works through the whole phrase again for every update. */
final class Whisper implements Engine {

    /** So much new sound before the text is worked out again. */
    private static final int STEP = SAMPLE_RATE;
    /** Longer phrases are continued as a new one, so that updates stay quick. */
    private static final int LONGEST = 12 * SAMPLE_RATE;
    private static final int THREADS = Math.max(1, Math.min(6, Runtime.getRuntime().availableProcessors() / 2));

    private static boolean loaded;

    private final WhisperJNI whisper;
    private final WhisperContext context;
    private final EngineChoice.Language language;

    Whisper(Path model, EngineChoice.Language language) throws IOException {
        synchronized (Whisper.class) {
            if (!loaded) {
                WhisperJNI.loadLibrary();
                WhisperJNI.setLibraryLogger(null);
                loaded = true;
            }
        }
        this.language = language;
        whisper = new WhisperJNI();
        context = whisper.init(model);
        if (context == null) {
            throw new IOException("Whisper cannot read " + model);
        }
    }

    @Override
    public Phrase phrase() {
        return new Phrase() {
            private final StringBuilder done = new StringBuilder();
            private float[] sound = new float[SAMPLE_RATE * 4];
            private int length;
            private int recognized;
            private String current = "";

            @Override
            public void add(float[] samples) {
                if (length + samples.length > LONGEST) {
                    update();
                    done.append(done.isEmpty() || current.isEmpty() ? "" : " ").append(current);
                    clear();
                }
                if (length + samples.length > sound.length) {
                    sound = Arrays.copyOf(sound, Math.max(length + samples.length, sound.length * 2));
                }
                System.arraycopy(samples, 0, sound, length, samples.length);
                length += samples.length;
            }

            @Override
            public String soFar() {
                if (length - recognized >= STEP) {
                    update();
                }
                return all();
            }

            @Override
            public String finish() {
                if (length > recognized) {
                    update();
                }
                String all = all();
                done.setLength(0);
                clear();
                return all;
            }

            private void update() {
                current = recognize(sound, length);
                recognized = length;
            }

            private String all() {
                return done.isEmpty() ? current : (done + " " + current).strip();
            }

            private void clear() {
                length = 0;
                recognized = 0;
                current = "";
            }

            @Override
            public void close() {}
        };
    }

    private String recognize(float[] sound, int length) {
        WhisperFullParams p = new WhisperFullParams(WhisperSamplingStrategy.GREEDY);
        p.nThreads = THREADS;
        p.language = language.code;
        p.noTimestamps = true;
        p.noContext = true;
        p.printProgress = false;
        p.printTimestamps = false;
        p.printRealtime = false;
        p.suppressNonSpeechTokens = true;
        p.temperatureInc = 0; // no second and third try: it has to keep up
        p.audioCtx = Math.min(1500, Math.max(512, length * 50 / SAMPLE_RATE + 128)); // look only as far as there is sound
        float[] input = Arrays.copyOf(sound, Math.max(length, SAMPLE_RATE * 5 / 4)); // it ignores anything below a second
        if (whisper.full(context, p, input, input.length) != 0) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < whisper.fullNSegments(context); i++) {
            text.append(whisper.fullGetSegmentText(context, i));
        }
        return clean(text.toString());
    }

    /** Without what Whisper writes for noise and silence, learned from the subtitles of films. */
    static String clean(String text) {
        String t = text.replaceAll("\\[[^\\]]*\\]|\\([^)]*\\)|\\*[^*]*\\*|♪", " ").replaceAll("\\s+", " ").strip();
        return t.matches("(?i).*(amara\\.org|untertitel(ung)? (der|von|im auftrag|des)|subtitles by).*") || t.matches("[\\p{Punct}\\s…]*") ? "" : t;
    }

    @Override
    public void close() {
        whisper.free(context);
    }
}
