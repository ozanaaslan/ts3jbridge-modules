package com.github.ozanaaslan.ts3jbridge.video;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

/** Measures how much this internet connection can send. Only when the user asks for it: the other side sees the IP address. */
final class Upload {

    static final String WHERE = "speed.cloudflare.com";
    static final int SECONDS = 5;
    private static final int CONNECTIONS = 4;
    private static final int PIECE = 1 << 14;
    private static final int MOST = 30_000_000; // bytes of each connection

    private Upload() {}

    static double measure() throws IOException, InterruptedException {
        return measure(URI.create("https://" + WHERE + "/__up"), SECONDS * 1000L);
    }

    /** @return Mbit/s. The first part does not count: connections begin slowly, and buffers fill at once. */
    static double measure(URI to, long millis) throws IOException, InterruptedException {
        AtomicLong sent = new AtomicLong();
        long end = System.nanoTime() + millis * 1_000_000;
        IOException[] problem = new IOException[1];
        Thread[] all = new Thread[CONNECTIONS];
        for (int i = 0; i < CONNECTIONS; i++) {
            all[i] = Sender.thread("video-upload", () -> {
                try {
                    send(to, sent, end);
                } catch (IOException e) {
                    synchronized (problem) {
                        problem[0] = e;
                    }
                }
            });
        }
        long begin = 0;
        long before = 0;
        long last = 0;
        long at = 0;
        long warm = end - millis * 750_000; // a quarter of the time
        while (System.nanoTime() < end && java.util.Arrays.stream(all).allMatch(Thread::isAlive)) {
            Thread.sleep(20);
            long now = System.nanoTime();
            if (now >= warm) {
                last = sent.get();
                at = now;
                if (begin == 0) {
                    begin = now;
                    before = last;
                }
            }
        }
        for (Thread t : all) {
            t.join(2000);
        }
        if (last <= before || at <= begin) {
            throw problem[0] != null ? problem[0] : new IOException("Nothing could be sent");
        }
        return (last - before) * 8 / ((at - begin) / 1000.0);
    }

    private static void send(URI to, AtomicLong sent, long end) throws IOException {
        HttpURLConnection c = (HttpURLConnection) to.toURL().openConnection();
        try {
            c.setConnectTimeout(4000);
            c.setReadTimeout(4000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/octet-stream");
            c.setFixedLengthStreamingMode(MOST);
            byte[] noise = new byte[PIECE];
            new Random().nextBytes(noise);
            OutputStream out = c.getOutputStream();
            for (int n = 0; n + PIECE <= MOST && System.nanoTime() < end; n += PIECE) {
                out.write(noise);
                sent.addAndGet(PIECE);
            }
        } finally {
            c.disconnect(); // in the middle of it: the time is over
        }
    }
}
