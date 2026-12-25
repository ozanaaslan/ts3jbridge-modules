package com.github.ozanaaslan.ts3jbridge.video;

import java.util.List;

/**
 * How the video is made, and with it what each viewer costs in upload.
 *
 * @param audio kbit/s of the sound
 * @param text  keep letters sharp instead of saving work
 * @param automatic it is only where to begin, and follows the connection
 * @param second whether people with slow connections get a smaller picture instead of missing some
 */
record Quality(int height, int rate, int kilobits, Encoder encoder, int audio, boolean text, Compression compression, boolean automatic, boolean second) {

    Quality(int height, int rate, int kilobits, Encoder encoder, int audio, boolean text) {
        this(height, rate, kilobits, encoder, audio, text, Compression.H264, false);
    }

    Quality(int height, int rate, int kilobits, Encoder encoder, int audio, boolean text, Compression compression, boolean automatic) {
        this(height, rate, kilobits, encoder, audio, text, compression, automatic, true);
    }

    enum Encoder {
        AUTO("Automatic"), CARD("Graphics card"), PROCESSOR("Processor");

        final String label;

        Encoder(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    static final List<Integer> HEIGHTS = List.of(360, 480, 720, 1080, 1440);
    static final List<Integer> RATES = List.of(5, 10, 15, 24, 30, 60);
    static final List<Integer> KILOBITS = List.of(500, 1000, 2000, 3000, 4000, 5000, 6000, 8000, 10_000, 15_000, 20_000);
    static final List<Integer> AUDIO = List.of(48, 64, 96, 128, 192, 256);

    enum Preset {
        AUTOMATIC("Automatic", new Quality(1080, 30, 5000, Encoder.AUTO, 128, false, Compression.H264, true)),
        READABLE("Readable text", new Quality(1080, 15, 5000, Encoder.AUTO, 96, true)),
        BALANCED("Balanced", new Quality(720, 30, 3000, Encoder.AUTO, 128, false)),
        SHARP("Sharp", new Quality(1080, 30, 6000, Encoder.AUTO, 128, false)),
        SMOOTH("Smooth motion", new Quality(720, 60, 5000, Encoder.AUTO, 128, false)),
        BEST("Sharp and smooth", new Quality(1080, 60, 10_000, Encoder.AUTO, 192, false)),
        SAVING("Low upload", new Quality(480, 24, 1000, Encoder.AUTO, 64, false));

        final String label;
        final Quality quality;

        Preset(String label, Quality quality) {
            this.label = label;
            this.quality = quality;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    static Quality usual() { // not a constant: the presets are made of this class, so one would be missing while the other loads
        return Preset.AUTOMATIC.quality;
    }

    /** Null if it is none of them. How it is packed, and the second one, do not count. */
    Preset preset() {
        if (automatic) {
            return Preset.AUTOMATIC;
        }
        for (Preset p : Preset.values()) {
            if (p.quality.with(encoder, compression).second(second).equals(this)) {
                return p;
            }
        }
        return null;
    }

    Quality with(Encoder other, Compression packed) {
        return new Quality(height, rate, kilobits, other, audio, text, packed, automatic, second);
    }

    /** What fits into a connection of so many kbit/s, over which it is sent once. Nothing exact, that has no limit. */
    Quality within(int most) {
        if (most == Integer.MAX_VALUE) {
            return this;
        }
        return new Quality(height, rate, Math.min(kilobits, Math.max(300, most - audio)), encoder, audio, text, compression == Compression.LOSSLESS ? Compression.H264 : compression, automatic, second);
    }

    Quality second(boolean on) {
        return new Quality(height, rate, kilobits, encoder, audio, text, compression, automatic, on);
    }

    /** What people with slow connections get; null if that would not help, or is not wanted. Needs about a quarter. */
    Quality smaller() {
        if (!second || compression == Compression.LOSSLESS || kilobits <= 1000) {
            return null;
        }
        return new Quality(height >= 1440 ? 720 : height >= 1080 ? 540 : 360, Math.min(30, rate), Math.max(500, kilobits / 4), encoder, audio, text, compression, automatic, false);
    }

    String save() {
        return height + " " + rate + " " + kilobits + " " + encoder.name() + " " + audio + " " + text + " " + compression.name() + " " + automatic + " " + second;
    }

    /** What was saved, also by earlier versions; the usual quality for everything else. */
    static Quality read(String saved) {
        switch (saved) {
            case "FAST" -> {
                return Preset.SMOOTH.quality;
            }
            case "SHARP" -> {
                return Preset.SHARP.quality;
            }
            default -> { }
        }
        try {
            String[] p = saved.split(" ");
            Quality q = new Quality(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]), Encoder.valueOf(p[3]), Integer.parseInt(p[4]),
                    Boolean.parseBoolean(p[5]), p.length < 7 ? Compression.H264 : Compression.valueOf(p[6]), p.length > 7 && Boolean.parseBoolean(p[7]), p.length < 9 || Boolean.parseBoolean(p[8]));
            return HEIGHTS.contains(q.height) && RATES.contains(q.rate) && KILOBITS.contains(q.kilobits) && AUDIO.contains(q.audio) ? q : usual();
        } catch (IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
            return usual();
        }
    }

    /** Whether it follows the connection. Lossless would not be lossless then. */
    boolean follows() {
        return automatic && compression != Compression.LOSSLESS;
    }

    /** kbit/s for one viewer. Nobody knows it for lossless: this is where people get fewer pictures. */
    int needs(boolean sound) {
        return (compression == Compression.LOSSLESS ? 40_000 : kilobits) + (sound ? audio : 0);
    }

    /** How many people can watch with this upload, if a quarter of it stays free for everything else. */
    int viewers(double megabits, boolean sound) {
        return (int) (megabits * 750 / needs(sound));
    }

    /** Fits a source into this quality: never larger, the same shape, even numbers. Lossless would be pointless if it was made smaller. */
    int[] fit(int w, int h) {
        int height = compression == Compression.LOSSLESS ? 1440 : this.height;
        double scale = Math.min(1, Math.min(height * 16 / 9.0 / w, height / (double) h));
        return new int[] {Math.max(16, (int) Math.round(w * scale / 2) * 2), Math.max(16, (int) Math.round(h * scale / 2) * 2)};
    }
}
