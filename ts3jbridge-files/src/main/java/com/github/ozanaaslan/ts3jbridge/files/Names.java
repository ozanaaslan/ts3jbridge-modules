package com.github.ozanaaslan.ts3jbridge.files;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/** File names from other people. */
final class Names {

    private static final Set<String> PROGRAMS = Set.of("exe", "msi", "bat", "cmd", "com", "scr", "pif", "ps1", "vbs", "vbe", "js", "jse", "wsf", "hta",
            "lnk", "url", "reg", "jar", "dll", "cpl", "msc", "iso", "img", "vhd", "vhdx", "sh", "run", "appimage", "desktop", "app", "dmg", "pkg", "command", "ts3_plugin", "deb", "rpm",
            "docm", "xlsm", "pptm", "chm", "appx", "msix");

    private Names() {}

    /** Only a name, never a path, and one that every system allows. */
    static String safe(String name) {
        String s = name.replaceAll("[\\p{Cntrl}\\p{Cf}\\p{Cs}<>:\"/\\\\|?*]", "_").strip().replaceAll("^\\.+", "_").replaceAll("[. ]+$", "");
        if (s.length() > 120) {
            int dot = s.lastIndexOf('.');
            String end = dot > 0 && s.length() - dot <= 12 ? s.substring(dot) : "";
            s = s.substring(0, 120 - end.length()) + end;
        }
        if (s.isEmpty()) {
            return "file";
        }
        String first = s.split("\\.", 2)[0].strip().toUpperCase(Locale.ROOT);
        return first.matches("CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|(COM|LPT)[0-9\u00b9\u00b2\u00b3]") ? "_" + s : s;
    }

    /** Whether opening it runs something. */
    static boolean isProgram(String name) {
        return PROGRAMS.contains(name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT));
    }

    /** This file, or with a number if there is one already. */
    static Path free(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String start = dot > 0 ? name.substring(0, dot) : name;
        String end = dot > 0 ? name.substring(dot) : "";
        Path p = file;
        for (int i = 2; Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS); i++) {
            p = file.resolveSibling(start + " (" + i + ")" + end);
        }
        return p;
    }

    /** Windows then warns before it runs something from another computer. */
    static void markAsForeign(Path file) {
        if (System.getProperty("os.name").startsWith("Windows")) {
            try (FileOutputStream out = new FileOutputStream(file + ":Zone.Identifier")) {
                out.write("[ZoneTransfer]\r\nZoneId=3\r\n".getBytes(StandardCharsets.US_ASCII));
            } catch (IOException e) {
                // a disk without that feature
            }
        }
    }

    static String size(long bytes) {
        if (bytes < 1000) {
            return bytes + " B";
        }
        String[] units = {"KB", "MB", "GB", "TB"};
        double v = bytes;
        int u = -1;
        while (v >= 999.5 && u < units.length - 1) {
            v /= 1000;
            u++;
        }
        return String.format(Locale.ROOT, v < 9.95 ? "%.1f %s" : "%.0f %s", v, units[u]);
    }

    static String time(double seconds) {
        long s = Math.round(seconds);
        return s < 60 ? Math.max(1, s) + " s" : s < 3600 ? s / 60 + " min " + s % 60 + " s" : s / 3600 + " h " + s % 3600 / 60 + " min";
    }
}
