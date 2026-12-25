package com.github.ozanaaslan.ts3jbridge.video;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Something that can be shared.
 *
 * @param id a handle of Windows, the number of an X11 window, the corner of a screen, or the camera
 * @param process whose sound belongs to it, 0 for everything
 */
record Source(Kind kind, String id, long process, int width, int height, String title, BufferedImage picture) {

    static final int WIDTH = 240;
    static final int HEIGHT = 135;

    enum Kind { SCREEN, WINDOW, CAMERA }

    static BufferedImage picture(byte[] points) {
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        ByteBuffer.wrap(points).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(((DataBufferInt) image.getRaster().getDataBuffer()).getData());
        return image;
    }
}
