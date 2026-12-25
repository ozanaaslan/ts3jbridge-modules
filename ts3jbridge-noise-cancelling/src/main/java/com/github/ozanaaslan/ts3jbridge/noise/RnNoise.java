package com.github.ozanaaslan.ts3jbridge.noise;

import java.util.Arrays;

/**
 * Removes noise from one voice, 10 ms (480 samples at 48 kHz) at a time. What comes out is 20 ms old:
 * the network looks one frame ahead before it decides.
 *
 * <p>A Java version of RNNoise 0.2 by Jean-Marc Valin and others, see {@code rnnoise/LICENSE.txt}.
 */
final class RnNoise implements Engine {

    private static final int FRAME = Engine.FRAME;
    private static final int WINDOW = 2 * FRAME;
    private static final int BINS = FRAME + 1;
    private static final int BANDS = Network.BANDS;
    /** Where the bands begin, in steps of 50 Hz: narrow for low tones, wide for high ones, as we hear. */
    private static final int[] EDGES = {0, 2, 4, 6, 8, 10, 12, 15, 18, 21, 24, 28, 32, 36, 41, 47, 53, 60, 68, 77, 87, 98, 110, 124, 140, 157, 176,
            198, 223, 251, 282, 317, 356, 400};
    private static final float[] FADE = new float[FRAME];
    private static final float[] DCT = new float[BANDS * BANDS];

    static {
        for (int i = 0; i < FRAME; i++) {
            double s = Math.sin(.5 * Math.PI * (i + .5) / FRAME);
            FADE[i] = (float) Math.sin(.5 * Math.PI * s * s);
        }
        for (int i = 0; i < BANDS; i++) {
            for (int j = 0; j < BANDS; j++) {
                DCT[i * BANDS + j] = (float) (Math.cos((i + .5) * j * Math.PI / BANDS) * (j == 0 ? Math.sqrt(.5) : 1) * Math.sqrt(2. / 22));
            }
        }
    }

    /** Sound as frequencies, with the energy per band. */
    private static final class Spectrum {
        final float[] re = new float[WINDOW];
        final float[] im = new float[WINDOW];
        final float[] energy = new float[BANDS];
    }

    private final Network network = Network.shared();
    private final Network.State state = new Network.State();
    private final Pitch pitch = new Pitch();
    private final Fft fft = new Fft(4, 4, 4, 3, 5);

    private final float[] clean = new float[FRAME];
    private final float[] last = new float[FRAME];
    private final float[] history = new float[Pitch.HISTORY];
    private final float[] tail = new float[FRAME];
    private final float[] lastGains = new float[BANDS];
    private float highPass0;
    private float highPass1;

    // The present frame, and the previous one, which is the one that leaves.
    private Spectrum sound = new Spectrum();
    private Spectrum lastSound = new Spectrum();
    private Spectrum periodic = new Spectrum();
    private Spectrum lastPeriodic = new Spectrum();
    private float[] likeness = new float[BANDS];
    private float[] lastLikeness = new float[BANDS];

    private final float[] window = new float[WINDOW];
    private final float[] zero = new float[WINDOW];
    private final float[] re = new float[WINDOW];
    private final float[] im = new float[WINDOW];
    private final float[] features = new float[Network.INPUTS];
    private final float[] bands = new float[BANDS];
    private final float[] gains = new float[BANDS];
    private final float[] perBin = new float[BINS];
    private final float[] sums = new float[BANDS + 2];

    @Override
    public int delay() {
        return 2 * FRAME;
    }

    @Override
    public void process(float[] samples) {
        denoise(samples, 0);
    }

    /** Replaces the frame at {@code at} and returns how likely it contains speech (0 to 1). */
    float denoise(float[] samples, int at) {
        for (int i = 0; i < FRAME; i++) { // removes rumble
            double x = samples[at + i];
            float y = (float) (x + highPass0);
            highPass0 = (float) (highPass1 + (-2 * x + 1.99599f * (double) y));
            highPass1 = (float) (x - 0.99600f * (double) y);
            clean[i] = y;
        }
        boolean silent = analyse();
        float speech = 0;
        if (!silent) {
            speech = network.run(state, features, gains);
            strengthenVoice();
            for (int i = 0; i < BANDS; i++) {
                gains[i] = Math.max(gains[i], .6f * lastGains[i]); // fade out, do not cut off
                lastGains[i] = gains[i];
            }
            spread(gains);
            for (int i = 0; i < BINS; i++) {
                lastSound.re[i] *= perBin[i];
                lastSound.im[i] *= perBin[i];
            }
        }
        toSamples(samples, at);

        Spectrum s = lastSound;
        lastSound = sound;
        sound = s;
        s = lastPeriodic;
        lastPeriodic = periodic;
        periodic = s;
        float[] l = lastLikeness;
        lastLikeness = likeness;
        likeness = l;
        return speech;
    }

    /** Describes the frame to the network. Returns true for silence. */
    private boolean analyse() {
        System.arraycopy(last, 0, window, 0, FRAME);
        System.arraycopy(clean, 0, window, FRAME, FRAME);
        System.arraycopy(clean, 0, last, 0, FRAME);
        toSpectrum(sound);

        System.arraycopy(history, FRAME, history, 0, history.length - FRAME);
        System.arraycopy(clean, 0, history, history.length - FRAME, FRAME);
        int period = pitch.find(history);
        System.arraycopy(history, history.length - WINDOW - period, window, 0, WINDOW);
        toSpectrum(periodic);

        perBand(sound, periodic, likeness);
        for (int i = 0; i < BANDS; i++) {
            likeness[i] = (float) (likeness[i] / Math.sqrt(.001 + sound.energy[i] * periodic.energy[i]));
        }
        cosines(likeness, BANDS);
        features[2 * BANDS] = .01f * (period - 300);
        float loudest = -2;
        float follow = -2;
        float total = 0;
        for (int i = 0; i < BANDS; i++) {
            float level = (float) Math.log10(1e-2 + sound.energy[i]);
            level = Math.max(loudest - 7, Math.max(follow - 1.5f, level));
            loudest = Math.max(loudest, level);
            follow = Math.max(follow - 1.5f, level);
            bands[i] = level;
            total += sound.energy[i];
        }
        if (total < 0.04f) {
            return true;
        }
        cosines(bands, 0);
        features[0] -= 12;
        features[1] -= 4;
        return false;
    }

    private void cosines(float[] in, int to) {
        for (int i = 0; i < BANDS; i++) {
            float sum = 0;
            for (int j = 0; j < BANDS; j++) {
                sum += in[j] * DCT[j * BANDS + i];
            }
            features[to + i] = sum;
        }
    }

    private void toSpectrum(Spectrum out) {
        fade();
        fft.transform(window, zero, out.re, out.im);
        for (int i = 0; i < BINS; i++) {
            out.re[i] /= WINDOW;
            out.im[i] /= WINDOW;
        }
        perBand(out, out, out.energy);
    }

    private void fade() {
        for (int i = 0; i < FRAME; i++) {
            window[i] *= FADE[i];
            window[WINDOW - 1 - i] *= FADE[i];
        }
    }

    /** How much two sounds have in common per band; of a sound with itself, that is its energy. */
    private void perBand(Spectrum a, Spectrum b, float[] out) {
        Arrays.fill(sums, 0);
        for (int band = 0; band <= BANDS; band++) {
            int from = EDGES[band];
            int size = EDGES[band + 1] - from;
            for (int j = 0; j < size; j++) {
                float part = (float) j / size;
                float value = a.re[from + j] * b.re[from + j] + a.im[from + j] * b.im[from + j];
                sums[band] += (1 - part) * value;
                sums[band + 1] += part * value;
            }
        }
        sums[1] = (sums[0] + sums[1]) * 2 / 3;
        sums[BANDS] = (sums[BANDS] + sums[BANDS + 1]) * 2 / 3;
        System.arraycopy(sums, 1, out, 0, BANDS);
    }

    /** From values per band to {@link #perBin}. Nothing above 20 kHz. */
    private void spread(float[] values) {
        Arrays.fill(perBin, 0);
        for (int j = 0; j < EDGES[1]; j++) {
            perBin[j] = values[0];
        }
        for (int band = 1; band < BANDS; band++) {
            int size = EDGES[band + 1] - EDGES[band];
            for (int j = 0; j < size; j++) {
                float part = (float) j / size;
                perBin[EDGES[band] + j] = (1 - part) * values[band - 1] + part * values[band];
            }
        }
        for (int j = EDGES[BANDS]; j < EDGES[BANDS + 1]; j++) {
            perBin[j] = values[BANDS - 1];
        }
    }

    /** Adds the sound of one period earlier: a voice repeats itself, noise between its tones does not. */
    private void strengthenVoice() {
        for (int i = 0; i < BANDS; i++) {
            float same = lastLikeness[i];
            float g = gains[i];
            float r = 1;
            if (same <= g) {
                r = (float) (same * same * (1 - g * g) / (.001 + g * g * (1 - same * same)));
                r = (float) Math.sqrt(Math.min(1, Math.max(0, r)));
            }
            bands[i] = (float) (r * Math.sqrt(lastSound.energy[i] / (1e-8 + lastPeriodic.energy[i])));
        }
        spread(bands);
        for (int i = 0; i < BINS; i++) {
            lastSound.re[i] += perBin[i] * lastPeriodic.re[i];
            lastSound.im[i] += perBin[i] * lastPeriodic.im[i];
        }
        perBand(lastSound, lastSound, bands);
        for (int i = 0; i < BANDS; i++) {
            bands[i] = (float) Math.sqrt(lastSound.energy[i] / (1e-8 + bands[i]));
        }
        spread(bands);
        for (int i = 0; i < BINS; i++) {
            lastSound.re[i] *= perBin[i];
            lastSound.im[i] *= perBin[i];
        }
    }

    private void toSamples(float[] out, int at) {
        Spectrum s = lastSound;
        for (int i = BINS; i < WINDOW; i++) {
            s.re[i] = s.re[WINDOW - i];
            s.im[i] = -s.im[WINDOW - i];
        }
        fft.transform(s.re, s.im, re, im);
        window[0] = re[0];
        for (int i = 1; i < WINDOW; i++) {
            window[i] = re[WINDOW - i]; // backwards: the inverse transform
        }
        fade();
        for (int i = 0; i < FRAME; i++) {
            out[at + i] = window[i] + tail[i];
        }
        System.arraycopy(window, FRAME, tail, 0, FRAME);
    }
}
