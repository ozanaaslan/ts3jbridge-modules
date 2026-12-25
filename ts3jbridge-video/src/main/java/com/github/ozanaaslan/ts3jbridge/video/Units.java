package com.github.ozanaaslan.ts3jbridge.video;

import java.util.function.Consumer;

/** Cuts streams into the pieces that can be sent and left out. */
final class Units {

    private Units() {}

    /** Takes the pictures out of an AVI, which says in front of each how long it is, so none has to wait for the next. */
    static final class Avi {
        private static final int LONGEST = 64 << 20;
        private final Consumer<byte[]> to;
        private final byte[] head = new byte[8];
        private int have;
        private boolean begun;
        private byte[] unit; // null: something else, left out
        private int left;
        private int at;

        Avi(Consumer<byte[]> to) {
            this.to = to;
        }

        void add(byte[] data, int length) {
            for (int i = 0; i < length;) {
                if (left > 0) {
                    int n = Math.min(left, length - i);
                    if (unit != null && at < unit.length) {
                        System.arraycopy(data, i, unit, at, Math.min(n, unit.length - at));
                    }
                    at += n;
                    left -= n;
                    i += n;
                    if (left == 0 && unit != null) {
                        to.accept(unit);
                    }
                } else if (!begun) {
                    System.arraycopy(head, 1, head, 0, 3);
                    head[3] = data[i++];
                    begun = head[0] == 'm' && head[1] == 'o' && head[2] == 'v' && head[3] == 'i';
                } else {
                    head[have++] = data[i++];
                    if (have == 8) {
                        have = 0;
                        int size = head[4] & 0xff | (head[5] & 0xff) << 8 | (head[6] & 0xff) << 16 | head[7] << 24;
                        if (size < 0 || size > LONGEST) {
                            throw new IllegalStateException("A picture of " + size + " bytes");
                        }
                        boolean picture = head[0] == '0' && head[1] == '0' && head[2] == 'd' && size > 0;
                        unit = picture ? new byte[size] : null;
                        left = size + (size & 1);
                        at = 0;
                    }
                }
            }
        }
    }

    /** What the helper for the graphics card writes: what it is, how old, how long, and the data. */
    static final class Pieces {
        interface To {
            /** @param age in milliseconds */
            void add(char kind, int age, byte[] data);
        }

        private static final int HEAD = 9;
        private static final int LONGEST = 64 << 20;
        private final To to;
        private final byte[] head = new byte[HEAD];
        private int have;
        private byte[] unit;
        private int at;

        Pieces(To to) {
            this.to = to;
        }

        void add(byte[] data, int length) {
            for (int i = 0; i < length;) {
                if (unit == null) {
                    head[have++] = data[i++];
                    if (have == HEAD) {
                        have = 0;
                        int size = number(5);
                        if (size < 0 || size > LONGEST) {
                            throw new IllegalStateException("A picture of " + size + " bytes");
                        }
                        unit = new byte[size];
                        at = 0;
                    }
                } else {
                    int n = Math.min(unit.length - at, length - i);
                    System.arraycopy(data, i, unit, at, n);
                    at += n;
                    i += n;
                }
                if (unit != null && at == unit.length) {
                    byte[] whole = unit;
                    unit = null;
                    to.add((char) head[0], number(1), whole);
                }
            }
        }

        private int number(int from) {
            return java.nio.ByteBuffer.wrap(head).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(from);
        }
    }

    /** Whether a viewer can begin with this picture (H.264). */
    static boolean isKey(byte[] unit) {
        for (int i = 0; i + 3 < unit.length; i++) {
            if (unit[i] == 0 && unit[i + 1] == 0 && unit[i + 2] == 1) {
                int type = unit[i + 3] & 31;
                if (type == 5) {
                    return true;
                }
                if (type == 1) {
                    return false;
                }
                i += 3;
            }
        }
        return false;
    }

    /** Ogg, cut into pages. The first two pages describe the sound: everybody needs them first. */
    static final class Sound {
        private byte[] rest = new byte[0];
        private final Consumer<byte[]> to;

        Sound(Consumer<byte[]> to) {
            this.to = to;
        }

        void add(byte[] data, int length) {
            byte[] all = java.util.Arrays.copyOf(rest, rest.length + length);
            System.arraycopy(data, 0, all, rest.length, length);
            int at = 0;
            while (all.length - at >= 27) {
                int parts = all[at + 26] & 0xff;
                int size = 27 + parts;
                if (all.length - at < size) {
                    break;
                }
                for (int i = 0; i < parts; i++) {
                    size += all[at + 27 + i] & 0xff;
                }
                if (all.length - at < size) {
                    break;
                }
                to.accept(java.util.Arrays.copyOfRange(all, at, at + size));
                at += size;
            }
            rest = java.util.Arrays.copyOfRange(all, at, all.length);
        }
    }
}
