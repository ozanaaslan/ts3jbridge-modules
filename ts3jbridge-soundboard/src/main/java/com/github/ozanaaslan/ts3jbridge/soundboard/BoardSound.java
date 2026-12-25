package com.github.ozanaaslan.ts3jbridge.soundboard;

import java.util.List;

/**
 * One button of the board.
 *
 * @param id     stays the same for good: hotkeys refer to it
 * @param file   name of the file in the board's own folder
 * @param volume percent, 100 = as in the file
 * @param from   seconds
 * @param to     seconds, 0 = to the end
 * @param color  1 to {@link Look#COLORS}, 0 = chosen by the board
 */
record BoardSound(String id, String file, String name, int volume, double from, double to, int color) {

    static final int MAX_VOLUME = 300;

    BoardSound {
        volume = Math.max(0, Math.min(MAX_VOLUME, volume));
        from = Math.max(0, Math.round(from * 1000) / 1000.0);
        to = to > from ? Math.round(to * 1000) / 1000.0 : 0;
        color = color < 0 || color > Look.COLORS ? 0 : color;
    }

    BoardSound(String id, String file, String name, int volume, double from, double to) {
        this(id, file, name, volume, from, to, 0);
    }

    List<String> save() {
        return List.of(file, name, String.valueOf(volume), String.valueOf(from), String.valueOf(to), String.valueOf(color));
    }

    /** Null if the saved values are damaged. */
    static BoardSound restore(String id, List<String> saved) {
        try {
            return new BoardSound(id, saved.get(0), saved.get(1), Integer.parseInt(saved.get(2)),
                    Double.parseDouble(saved.get(3)), Double.parseDouble(saved.get(4)),
                    saved.size() > 5 ? Integer.parseInt(saved.get(5)) : 0); // older boards have no colour
        } catch (IndexOutOfBoundsException | NumberFormatException e) {
            return null;
        }
    }
}
