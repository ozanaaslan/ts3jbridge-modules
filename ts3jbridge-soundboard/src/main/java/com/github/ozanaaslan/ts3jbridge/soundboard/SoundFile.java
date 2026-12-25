package com.github.ozanaaslan.ts3jbridge.soundboard;

import com.github.ozanaaslan.ts3jbridge.api.audio.AudioClip;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javazoom.jl.decoder.Bitstream;
import javazoom.jl.decoder.Decoder;
import javazoom.jl.decoder.Header;
import javazoom.jl.decoder.JavaLayerException;
import javazoom.jl.decoder.SampleBuffer;

/** Reads MP3 files, and what Java reads by itself. */
final class SoundFile {

    static final List<String> ENDINGS = List.of("mp3", "wav", "aiff", "aif", "au");
    static final int MAX_SECONDS = 300;

    private SoundFile() {}

    static boolean isSound(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return ENDINGS.stream().anyMatch(e -> name.endsWith("." + e));
    }

    static AudioClip load(Path file) throws IOException {
        boolean mp3 = file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".mp3");
        AudioClip clip = mp3 ? mp3(file) : AudioClip.load(file);
        if (clip.frames() == 0) {
            throw new IOException(file.getFileName() + " contains no sound");
        }
        if (clip.seconds() > MAX_SECONDS + 1) {
            throw tooLong(file);
        }
        return clip;
    }

    private static IOException tooLong(Path file) {
        return new IOException(file.getFileName() + " is longer than " + MAX_SECONDS / 60 + " minutes");
    }

    private static AudioClip mp3(Path file) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int rate = 0;
        int channels = 0;
        double seconds = 0;
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            Bitstream stream = new Bitstream(in);
            Decoder decoder = new Decoder();
            for (Header header; (header = stream.readFrame()) != null; stream.closeFrame()) {
                SampleBuffer samples;
                try {
                    samples = (SampleBuffer) decoder.decodeFrame(header, stream);
                } catch (ArrayIndexOutOfBoundsException damaged) {
                    continue; // one bad frame does not spoil the rest
                }
                if (rate == 0) {
                    rate = samples.getSampleFrequency();
                    channels = samples.getChannelCount();
                } else if (rate != samples.getSampleFrequency() || channels != samples.getChannelCount()) {
                    continue; // not part of this sound
                }
                short[] s = samples.getBuffer();
                for (int i = 0; i < samples.getBufferLength(); i++) {
                    bytes.write(s[i]);
                    bytes.write(s[i] >> 8);
                }
                seconds += samples.getBufferLength() / (double) channels / rate;
                if (seconds > MAX_SECONDS) {
                    throw tooLong(file);
                }
            }
        } catch (JavaLayerException e) {
            throw new IOException(file.getFileName() + " cannot be read as MP3", e);
        }
        if (rate == 0) {
            throw new IOException(file.getFileName() + " contains no sound");
        }
        AudioFormat format = new AudioFormat(rate, 16, channels, true, false);
        return AudioClip.read(new AudioInputStream(new ByteArrayInputStream(bytes.toByteArray()), format, bytes.size() / 2 / channels));
    }
}
