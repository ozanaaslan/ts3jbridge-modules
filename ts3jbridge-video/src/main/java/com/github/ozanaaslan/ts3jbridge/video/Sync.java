package com.github.ozanaaslan.ts3jbridge.video;

import java.util.ArrayDeque;

/**
 * Keeps picture and sound together. Both carry the time when they were recorded; what takes longer to get here decides
 * when they are shown and heard. All times in milliseconds.
 */
final class Sync {

    private static final int WINDOW = 5000;
    private static final int LATE = 250; // whatever is that much later than the fastest was held up, or is old
    private static final double SLOWER = 0.02; // how fast the delay gets smaller again

    private record Seen(double at, double offset) {}

    private static final class Kind {
        final ArrayDeque<Seen> seen = new ArrayDeque<>();
        boolean any;
        double usual;

        void add(double now, double offset) {
            seen.add(new Seen(now, offset));
            while (now - seen.peek().at > WINDOW || seen.size() > 1000) {
                seen.remove();
            }
            double fastest = seen.stream().mapToDouble(Seen::offset).min().orElse(offset);
            usual = seen.stream().mapToDouble(Seen::offset).filter(o -> o < fastest + LATE).max().orElse(offset);
            any = true;
        }
    }

    private final Kind picture = new Kind();
    private final Kind sound = new Kind();
    private double delay = Double.NaN;
    private double changed;

    static double now() {
        return System.nanoTime() / 1e6;
    }

    /** @param ready when it can be shown at the earliest */
    synchronized void picture(int recorded, double now, double ready) {
        picture.add(now, ready - recorded);
        follow(now);
    }

    /** @param ready when it can be heard at the earliest */
    synchronized void sound(int recorded, double now, double ready) {
        sound.add(now, ready - recorded);
        follow(now);
    }

    private void follow(double now) {
        double wanted = Math.max(picture.any ? picture.usual : Double.NEGATIVE_INFINITY, sound.any ? sound.usual : Double.NEGATIVE_INFINITY);
        if (Double.isNaN(delay) || wanted > delay || delay - wanted > LATE) {
            delay = wanted;
        } else {
            delay = Math.max(wanted, delay - (now - changed) * SLOWER);
        }
        changed = now;
    }

    /** When something that was recorded then has to be seen or heard. */
    synchronized double due(int recorded) {
        return Double.isNaN(delay) ? 0 : recorded + delay;
    }
}
