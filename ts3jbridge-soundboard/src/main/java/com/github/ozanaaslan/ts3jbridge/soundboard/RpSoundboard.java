package com.github.ozanaaslan.ts3jbridge.soundboard;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads the sound list of the native plugin "RP Soundboard" ({@code rp_soundboard.ini}). */
final class RpSoundboard {

    /** The {@code sound} still has no id, and no file in our own folder. */
    record Entry(Path source, BoardSound sound) {}

    private static final Pattern VALUE = Pattern.compile("(\\d+)\\\\(\\w+)=(.*)");

    private RpSoundboard() {}

    /** All its boards together; a file that is on several boards comes once. */
    static List<Entry> read(List<String> lines) {
        Map<String, Entry> result = new java.util.LinkedHashMap<>();
        Map<Integer, Map<String, String>> board = new TreeMap<>();
        boolean files = false;
        for (String line : lines) {
            if (line.startsWith("[")) {
                collect(board, result);
                files = line.startsWith("[files");
                continue;
            }
            Matcher m = VALUE.matcher(line);
            if (files && m.matches() && m.group(1).length() < 6) {
                board.computeIfAbsent(Integer.valueOf(m.group(1)), k -> new java.util.HashMap<>()).put(m.group(2), unescape(m.group(3)));
            }
        }
        collect(board, result);
        return new ArrayList<>(result.values());
    }

    private static void collect(Map<Integer, Map<String, String>> board, Map<String, Entry> result) {
        for (Map<String, String> v : board.values()) {
            String path = v.getOrDefault("path", "");
            try {
                if (!path.isBlank()) {
                    result.putIfAbsent(path, entry(Path.of(path), v));
                }
            } catch (InvalidPathException | NumberFormatException damaged) {
                // leave out this one
            }
        }
        board.clear();
    }

    private static Entry entry(Path path, Map<String, String> v) {
        double from = 0;
        double to = 0;
        if (v.getOrDefault("cropEnabled", "false").equals("true")) {
            from = seconds(v, "cropStart");
            double stop = seconds(v, "cropStop");
            boolean isLength = v.getOrDefault("cropStopAfterAt", "0").equals("0"); // "stop after", not "stop at"
            to = stop <= 0 ? 0 : isLength ? from + stop : stop;
        }
        String name = v.getOrDefault("customText", "");
        double decibels = Double.parseDouble(v.getOrDefault("volume", "0"));
        return new Entry(path, new BoardSound("", "", name.isBlank() ? nameOf(path) : name,
                (int) Math.round(100 * Math.pow(10, decibels / 20)), from, to));
    }

    private static double seconds(Map<String, String> v, String key) {
        double value = Double.parseDouble(v.getOrDefault(key + "Value", "0"));
        return v.getOrDefault(key + "Unit", "0").equals("0") ? value / 1000 : value;
    }

    static String nameOf(Path file) {
        return file.getFileName().toString().replaceFirst("\\.[^.]*$", "");
    }

    /** Qt writes special characters as {@code \x4e2d} and puts some values in quotes. */
    private static String unescape(String s) {
        if (s.length() > 1 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1);
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 == s.length()) {
                out.append(c);
            } else if (s.charAt(++i) == 'x') {
                int code = 0;
                while (i + 1 < s.length() && Character.digit(s.charAt(i + 1), 16) >= 0) {
                    code = code * 16 + Character.digit(s.charAt(++i), 16);
                }
                out.append((char) code);
            } else {
                out.append(s.charAt(i));
            }
        }
        return out.toString();
    }
}
