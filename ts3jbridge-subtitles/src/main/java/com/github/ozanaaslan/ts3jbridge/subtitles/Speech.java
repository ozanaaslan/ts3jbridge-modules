package com.github.ozanaaslan.ts3jbridge.subtitles;

import com.github.ozanaaslan.ts3jbridge.api.audio.AudioBlock;
import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Takes the voices from the audio threads and turns them into text on a thread of its own.
 *
 * @param <K> who is talking
 */
final class Speech<K> {

    interface Output<K> {
        /** @param last whether this phrase is over */
        void text(K who, String text, boolean last);
    }

    /** Quieter is a pause. About -46 dB. */
    static final double SILENCE = 0.005;
    private static final long PAUSE = 700;
    /** Blocks that may wait, about half a minute of one voice. More than that and we would only get later and later. */
    private static final int MOST_WAITING = 1500;

    private record Sound<K>(K who, float[] samples) {}

    private static final class Voice {
        private Engine.Phrase phrase;
        private float[] before = {}; // the quiet block before the first word
        private long loud = now();
        private boolean talking;
        private boolean changed;
        private String shown = "";
    }

    private final Output<K> output;
    private final Logger logger;
    private final LinkedBlockingQueue<Sound<K>> waiting = new LinkedBlockingQueue<>(MOST_WAITING);
    private final Map<K, Voice> voices = new HashMap<>(); // worker
    private final Thread worker;
    private volatile Callable<Engine> wanted;
    private volatile boolean stopped;
    private volatile boolean ready;
    private final java.util.concurrent.atomic.AtomicInteger lost = new java.util.concurrent.atomic.AtomicInteger();
    private long told; // worker
    private Engine engine; // worker

    Speech(Callable<Engine> engine, Output<K> output, Logger logger) {
        this.wanted = engine;
        this.output = output;
        this.logger = logger;
        worker = new Thread(this::work, "subtitles");
        worker.setDaemon(true);
        worker.setPriority(Thread.NORM_PRIORITY - 1);
        worker.start();
    }

    /** Any thread, also an audio thread. */
    void hear(K who, AudioBlock block) {
        if (ready && !stopped && !waiting.offer(new Sound<>(who, convert(block)))) {
            lost.incrementAndGet();
        }
    }

    /** One channel with a third of the samples; averaging is filter enough for speech. */
    static float[] convert(AudioBlock block) {
        short[] in = block.samples();
        int channels = block.channels();
        int step = AudioBlock.SAMPLE_RATE / Engine.SAMPLE_RATE;
        float[] out = new float[block.frames() / step];
        for (int i = 0; i < out.length; i++) {
            int sum = 0;
            for (int k = i * step * channels; k < (i + 1) * step * channels; k++) {
                sum += in[k];
            }
            out[i] = sum / (float) (step * channels) / 32768;
        }
        return out;
    }

    /** Before the engine is loaded, nothing is heard. */
    boolean ready() {
        return ready;
    }

    void use(Callable<Engine> engine) {
        wanted = engine;
    }

    /** Waits a moment for the engine to let go of its memory. */
    void stop() {
        stopped = true;
        worker.interrupt();
        try {
            worker.join(4000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void work() {
        try {
            while (!stopped) {
                Callable<Engine> next = wanted;
                if (next != null) {
                    change(next);
                }
                Sound<K> sound = waiting.poll(100, TimeUnit.MILLISECONDS);
                if (sound != null && engine != null) {
                    hear(sound);
                }
                if (waiting.isEmpty() && engine != null) {
                    update();
                }
            }
        } catch (InterruptedException e) {
            // stopped
        } catch (Throwable t) {
            logger.error("Speech recognition stopped", t);
        } finally {
            ready = false;
            closeEngine();
        }
    }

    private void change(Callable<Engine> next) {
        wanted = null;
        ready = false;
        closeEngine();
        waiting.clear();
        long start = System.nanoTime();
        try {
            engine = next.call();
            ready = true;
            logger.info("Speech recognition ready: {} in {} ms", engine.getClass().getSimpleName(), (System.nanoTime() - start) / 1_000_000);
        } catch (Exception | LinkageError e) {
            logger.error("Speech recognition is not available: {}", e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private void closeEngine() {
        voices.forEach((who, voice) -> {
            if (voice.phrase != null) {
                voice.phrase.close();
            }
            if (voice.talking) {
                output.text(who, voice.shown, true);
            }
        });
        voices.clear();
        if (engine != null) {
            engine.close();
            engine = null;
        }
    }

    private void hear(Sound<K> sound) {
        Voice voice = voices.computeIfAbsent(sound.who, k -> new Voice());
        double sum = 0;
        for (float s : sound.samples) {
            sum += s * s;
        }
        boolean loud = Math.sqrt(sum / Math.max(1, sound.samples.length)) > SILENCE;
        if (loud) {
            voice.loud = now();
        }
        if (!voice.talking) {
            if (!loud) {
                voice.before = sound.samples;
                return;
            }
            voice.talking = true;
            if (voice.phrase == null) {
                voice.phrase = engine.phrase();
            }
            voice.phrase.add(voice.before);
        }
        voice.phrase.add(sound.samples);
        voice.changed = true;
    }

    private void update() {
        long now = now();
        if (lost.get() > 0 && now - told > 60_000) {
            told = now;
            logger.warn("This computer is too slow for the subtitles: {} s of speech left out", Math.max(1, lost.getAndSet(0) / 50));
        }
        voices.entrySet().removeIf(e -> {
            Voice voice = e.getValue();
            if (voice.talking && now - voice.loud > PAUSE) {
                voice.talking = false;
                voice.changed = false;
                voice.before = new float[0];
                long start = System.nanoTime();
                String said = voice.phrase.finish();
                output.text(e.getKey(), said, true);
                logger.debug("A phrase with {} characters, finished in {} ms, {} blocks waiting", said.length(), (System.nanoTime() - start) / 1_000_000, waiting.size());
                voice.shown = "";
            } else if (voice.talking && voice.changed) {
                voice.changed = false;
                String text = voice.phrase.soFar();
                if (!text.equals(voice.shown)) {
                    voice.shown = text;
                    output.text(e.getKey(), text, false);
                }
            } else if (!voice.talking && now - voice.loud > 60_000) { // people come and go
                if (voice.phrase != null) {
                    voice.phrase.close();
                }
                return true;
            }
            return false;
        });
    }

    private static long now() {
        return System.nanoTime() / 1_000_000;
    }
}
