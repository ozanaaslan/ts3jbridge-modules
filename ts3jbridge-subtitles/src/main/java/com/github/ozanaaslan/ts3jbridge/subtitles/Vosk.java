package com.github.ozanaaslan.ts3jbridge.subtitles;

import java.io.IOException;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.vosk.LibVosk;
import org.vosk.LogLevel;
import org.vosk.Model;
import org.vosk.Recognizer;

/** Follows every word at once; no punctuation. */
final class Vosk implements Engine {

    private static final Pattern TEXT = Pattern.compile("\"(?:text|partial)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    private final Model model;

    Vosk(Path folder) throws IOException {
        LibVosk.setLogLevel(LogLevel.WARNINGS);
        model = new Model(folder.toString());
    }

    @Override
    public Phrase phrase() {
        Recognizer recognizer;
        try {
            recognizer = new Recognizer(model, SAMPLE_RATE);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return new Phrase() {
            private final StringBuilder done = new StringBuilder();

            @Override
            public void add(float[] samples) {
                short[] pcm = new short[samples.length];
                for (int i = 0; i < pcm.length; i++) {
                    pcm[i] = (short) (Math.max(-1, Math.min(1, samples[i])) * 32767);
                }
                if (recognizer.acceptWaveForm(pcm, pcm.length)) { // it found an end by itself
                    append(done, text(recognizer.getResult()));
                }
            }

            @Override
            public String soFar() {
                return append(new StringBuilder(done), text(recognizer.getPartialResult())).toString();
            }

            @Override
            public String finish() {
                String all = append(done, text(recognizer.getFinalResult())).toString();
                done.setLength(0);
                recognizer.reset();
                return all;
            }

            @Override
            public void close() {
                recognizer.close();
            }
        };
    }

    private static StringBuilder append(StringBuilder to, String text) {
        if (!text.isBlank()) {
            to.append(to.isEmpty() ? "" : " ").append(text);
        }
        return to;
    }

    /** The one text in Vosk's JSON answer. */
    static String text(String json) {
        Matcher m = TEXT.matcher(json);
        return m.find() ? m.group(1).replace("\\\"", "\"").replace("\\\\", "\\") : "";
    }

    @Override
    public void close() {
        model.close();
    }
}
