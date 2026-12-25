package com.github.ozanaaslan.ts3jbridge.video;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** How the pictures are packed. Everybody with this module can unpack all of them. */
enum Compression {

    H264("H.264", "Works everywhere, also with earlier versions of this module"),
    H265("H.265", "Needs about a third less upload for the same picture. Made by the graphics card"),
    AV1("AV1", "Needs the least upload. Only newer graphics cards can make it"),
    LOSSLESS("Lossless", "Every point exactly as on your screen. Moving pictures need very much upload, a still screen hardly any");

    final String label;
    final String hint;

    Compression(String label, String hint) {
        this.label = label;
        this.hint = hint;
    }

    @Override
    public String toString() {
        return label;
    }

    /** Whether a viewer can begin with this picture. */
    boolean isKey(byte[] unit) {
        return switch (this) {
            case H264 -> Units.isKey(unit);
            case H265 -> h265(unit);
            case AV1 -> av1(unit);
            case LOSSLESS -> vp9(unit);
        };
    }

    private static boolean h265(byte[] u) {
        for (int i = 0; i + 3 < u.length; i++) {
            if (u[i] == 0 && u[i + 1] == 0 && u[i + 2] == 1) {
                int type = u[i + 3] >> 1 & 63;
                if (type < 32) {
                    return type >= 16 && type <= 21;
                }
                i += 3;
            }
        }
        return false;
    }

    /** A description of the whole video only stands in front of pictures to begin with. */
    private static boolean av1(byte[] u) {
        int at = 0;
        while (at < u.length) {
            int head = u[at++];
            int type = head >> 3 & 15;
            if (type == 1) {
                return true;
            }
            if ((head & 4) != 0) {
                at++;
            }
            if ((head & 2) == 0) {
                return false; // goes to the end
            }
            long size = 0;
            for (int i = 0; i < 8 && at < u.length; i++) {
                int b = u[at++];
                size |= (long) (b & 127) << 7 * i;
                if (b >= 0) {
                    break;
                }
            }
            if (size < 0 || size > u.length - at) {
                return false;
            }
            at += (int) size;
        }
        return false;
    }

    private static boolean vp9(byte[] u) {
        if (u.length == 0 || (u[0] & 0xC0) != 0x80) {
            return false;
        }
        int bit = (u[0] & 0x30) == 0x30 ? 1 : 0; // the fourth profile has one more
        return (u[0] >> 3 - bit & 1) == 0 && (u[0] >> 2 - bit & 1) == 0; // not shown again, and complete
    }

    // ---- for the program that unpacks it

    String format() {
        return switch (this) {
            case H264 -> "h264";
            case H265 -> "hevc";
            case AV1, LOSSLESS -> "ivf";
        };
    }

    /** What comes before the first picture. */
    byte[] head(int width, int height) {
        if (this == H264 || this == H265) {
            return new byte[0];
        }
        return ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).put("DKIF".getBytes(StandardCharsets.US_ASCII)).putShort((short) 0).putShort((short) 32)
                .put((this == AV1 ? "AV01" : "VP90").getBytes(StandardCharsets.US_ASCII)).putShort((short) width).putShort((short) height).putInt(1000).putInt(1).array();
    }

    /** What comes before a picture. */
    byte[] before(byte[] unit, long number) {
        return this == H264 || this == H265 ? new byte[0] : ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(unit.length).putLong(number).array();
    }

    /** What comes after a picture: the unpacker only starts with it when the next one begins. */
    byte[] after() {
        return switch (this) {
            case H264 -> new byte[] {0, 0, 0, 1, 9, (byte) 0xF0};
            case H265 -> new byte[] {0, 0, 0, 1, 0x46, 1, 0x50};
            case AV1, LOSSLESS -> new byte[0];
        };
    }
}
