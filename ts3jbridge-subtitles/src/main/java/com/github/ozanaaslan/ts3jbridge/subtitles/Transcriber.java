package com.github.ozanaaslan.ts3jbridge.subtitles;

import com.github.ozanaaslan.ts3jbridge.api.audio.AudioBlock;

/** Turns recorded speech into text, for other modules. Get one from {@link SubtitlesModule#transcriber()}; use it from one thread. */
public final class Transcriber implements AutoCloseable {

    private final Engine engine;
    private final Engine.Phrase phrase;

    Transcriber(Engine engine) {
        this.engine = engine;
        this.phrase = engine.phrase();
    }

    /** @param speech what one person says until a pause, one channel with 48,000 samples per second */
    public String text(short[] speech) {
        float[] low = Speech.convert(new AudioBlock(speech, 1));
        int step = Engine.SAMPLE_RATE / 10;
        for (int i = 0; i < low.length; i += step) {
            phrase.add(java.util.Arrays.copyOfRange(low, i, Math.min(low.length, i + step)));
        }
        return phrase.finish();
    }

    @Override
    public void close() {
        phrase.close();
        engine.close();
    }
}
