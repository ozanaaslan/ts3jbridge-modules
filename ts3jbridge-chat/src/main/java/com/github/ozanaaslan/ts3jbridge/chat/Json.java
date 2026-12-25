package com.github.ozanaaslan.ts3jbridge.chat;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Writes JSON for the page. */
final class Json {

    private Json() {}

    static String of(Object v) {
        if (v == null || v instanceof Number || v instanceof Boolean) {
            return String.valueOf(v);
        }
        if (v instanceof Map<?, ?> m) {
            return m.entrySet().stream().map(e -> text(String.valueOf(e.getKey())) + ":" + of(e.getValue())).collect(Collectors.joining(",", "{", "}"));
        }
        if (v instanceof List<?> l) {
            return l.stream().map(Json::of).collect(Collectors.joining(",", "[", "]"));
        }
        return text(v.toString());
    }

    private static String text(String s) {
        StringBuilder b = new StringBuilder(s.length() + 16).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                b.append('\\').append(c);
            } else if (c < ' ' || c == '\u2028' || c == '\u2029') {
                b.append(String.format("\\u%04x", (int) c));
            } else {
                b.append(c);
            }
        }
        return b.append('"').toString();
    }
}
