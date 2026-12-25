package com.github.ozanaaslan.ts3jbridge.video;

import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Who shares something in the channel and who watches it, also for people who are not connected with each other.
 * Only the one who shares says so, and only to those who may watch. Messages through the server: {@code who} asks
 * everybody in a new channel, {@code me} answers, {@code on|SCREEN|3,7} is a video with its viewers, {@code off} its end.
 * TeamSpeak drops messages if there are too many, so the important ones are said again after a while. One thread.
 */
final class Presence {

    /** What somebody shares, and the client IDs of those who watch. */
    record Status(String kind, Set<Integer> viewers) {

        static Status read(String text) {
            String[] p = text.split("\\|", -1);
            if (p.length != 3 || !p[0].equals("on") || !Set.of("SCREEN", "WINDOW", "CAMERA").contains(p[1]) || !p[2].matches("(\\d{1,9}(,\\d{1,9}){0,199})?")) {
                return null;
            }
            Set<Integer> ids = new TreeSet<>();
            for (String id : p[2].split(",")) {
                if (!id.isEmpty()) {
                    ids.add(Integer.parseInt(id));
                }
            }
            return new Status(p[1], ids);
        }

        @Override
        public String toString() {
            return "on|" + kind + "|" + viewers.stream().sorted().limit(200).map(String::valueOf).collect(Collectors.joining(","));
        }
    }

    interface World {
        void toChannel(String text);

        void to(Person who, String text);

        void changed();
    }

    private final World world;
    private final Map<Person, Status> streams = new HashMap<>();
    private final Set<Person> known = new HashSet<>(); // have the module
    private final Map<Person, String> told = new HashMap<>();
    private static final int REPEAT = 15; // seconds

    private Object place;
    private int looks; // since the user is here
    private int ended = -1; // the look when the own video ended
    private boolean shared;

    Presence(World world) {
        this.world = world;
    }

    void received(Person from, String text) {
        switch (text) {
            case "who" -> {
                known.add(from);
                told.remove(from);
                world.to(from, "me");
            }
            case "me" -> known.add(from);
            case "off" -> {
                known.add(from);
                if (streams.remove(from) != null) {
                    world.changed();
                }
            }
            default -> {
                Status s = Status.read(text);
                if (s != null) {
                    known.add(from);
                    if (!s.equals(streams.put(from, s))) {
                        world.changed();
                    }
                }
            }
        }
    }

    /**
     * Once a second.
     *
     * @param where the channel; anything that is another one after a move
     * @param here the others in it
     * @param may those of them who may know what the user shares
     * @param own null if the user shares nothing
     */
    void look(Object where, Collection<Person> here, Collection<Person> may, Status own) {
        if (!where.equals(place)) {
            place = where;
            looks = 0;
            told.clear();
            world.toChannel("who");
        } else if (++looks == 5 || looks == 30) {
            world.toChannel("who");
        }
        if (shared && own == null) {
            ended = looks;
        }
        shared = own != null;
        boolean again = own != null ? looks % REPEAT == REPEAT - 1 : ended >= 0 && looks == ended + 5;
        Set<Person> there = Set.copyOf(here);
        known.retainAll(there);
        told.keySet().retainAll(there);
        if (streams.keySet().retainAll(there)) {
            world.changed();
        }
        for (Person p : known) {
            String text = own != null && may.contains(p) ? own.toString() : "off";
            String last = told.put(p, text);
            if (!text.equals(last == null ? "off" : last) || again && (own == null || !text.equals("off"))) {
                world.to(p, text);
            }
        }
    }

    /** Nowhere any more. */
    void clear() {
        place = null;
        ended = -1;
        shared = false;
        known.clear();
        told.clear();
        if (!streams.isEmpty()) {
            streams.clear();
            world.changed();
        }
    }

    Map<Person, Status> streams() {
        return Map.copyOf(streams);
    }

    List<Person> knownPeople() {
        return List.copyOf(known);
    }
}
