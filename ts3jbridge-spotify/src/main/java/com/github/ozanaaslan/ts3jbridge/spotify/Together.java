package com.github.ozanaaslan.ts3jbridge.spotify;

import com.github.ozanaaslan.ts3jbridge.api.util.Places;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Who shares, who listens along, and what follows from it. Knows neither TeamSpeak nor Windows, so that
 * several users can be simulated in a test.
 *
 * @param <P> a person
 */
final class Together<P> {

    interface World<P> {
        long now();

        void sendToChannel(String text);

        void sendTo(P person, String text);

        /** Whether this person is in the same channel as me. */
        boolean isHere(P person);

        /** The channel I am in; anything that changes when I move. Null without a connection. */
        Object place();

        /** Everybody else in my channel. */
        List<P> here();

        /** Whether this person may know what I hear. */
        boolean allows(P person);

        /** Nothing from this person is looked at. */
        boolean blocks(P person);

        String name(P person);

        /** Whether the Spotify of this computer can play it. */
        default boolean canStart(Song song) {
            return song.canBeStarted();
        }

        /** The controls of my own Spotify, or null if they are off. */
        Player player();

        void tell(String text);
    }

    /** A song counts as in time up to this distance. */
    static final long TOLERANCE = 2000;
    /** Skipping quickly through songs sends only the last one. */
    private static final long SETTLE = 400;
    private static final long AT_MOST_EVERY = 1000;
    /** Now and then the state is repeated, which also shows that the other one is still there. */
    private static final long REPEAT = 30_000;
    private static final long GONE = 75_000;
    private static final long START_TAKES = 20_000;
    private static final int MAX_HOSTS = 50;

    private final World<P> world;
    private final Map<P, Playback> hosts = new LinkedHashMap<>();
    private final Set<P> listeners = new HashSet<>();
    private boolean sharing;
    private Playback mine;
    private boolean changed;
    private long changedAt;
    private long sentAt = Long.MIN_VALUE / 2;
    private boolean told;
    private P leader;
    private Song starting;
    private long startingSince;
    /** This song could not be started; it is not tried again and again. */
    private Song failed;
    /** A song has just started: whatever the leader did meanwhile is still to be done. */
    private boolean recheck;
    private Object place;

    Together(World<P> world) {
        this.world = world;
    }

    // ---- what the user does

    synchronized void share(boolean on) {
        if (sharing == on) {
            return;
        }
        sharing = on;
        if (on) {
            touch();
        } else {
            stopSharing();
        }
    }

    /** Who may know what I hear has changed for this person. */
    synchronized void audienceChanged(P person) {
        if (world.allows(person)) {
            touch();
        } else {
            leaveOut(person);
        }
    }

    private void leaveOut(P person) {
        listeners.remove(person);
        if (told && world.isHere(person)) {
            world.sendTo(person, Message.of(Message.Kind.OFF));
        }
    }

    /** To everybody in the channel who may know what I hear. */
    private void sendState(String text) {
        List<P> here = world.here();
        if (here.stream().allMatch(world::allows)) {
            world.sendToChannel(text);
        } else {
            here.stream().filter(world::allows).forEach(p -> world.sendTo(p, text));
        }
    }

    synchronized void listenTo(P person) {
        Playback p = hosts.get(person);
        if (p == null || person.equals(leader)) {
            return;
        }
        if (!world.canStart(p.song())) {
            world.tell(p.song().canBeStarted() ? "This cannot be played along: " + world.name(person) + " uses Linux, where Spotify does not say which album it is from."
                    : "This cannot be played along: Spotify does not say where to find it.");
            return;
        }
        stopListening();
        if (sharing) {
            stopSharing(); // nobody follows somebody who follows
        }
        leader = person;
        starting = null;
        failed = null;
        recheck = false;
        world.sendTo(person, Message.of(Message.Kind.JOIN));
        follow();
    }

    synchronized void stopListening() {
        if (leader == null) {
            return;
        }
        if (world.isHere(leader)) {
            world.sendTo(leader, Message.of(Message.Kind.LEAVE));
        }
        leader = null;
        starting = null;
        if (sharing) {
            touch();
        }
    }

    /** Before the module is switched off. */
    synchronized void close() {
        stopListening();
        share(false);
    }

    // ---- what happens

    synchronized void playback(Playback now) {
        Playback before = mine;
        mine = now;
        if (now == null ? before != null : before == null || !now.song().equals(before.song()) || now.playing() != before.playing()
                || Math.abs(now.positionMs() - before.positionAt(now.time())) > TOLERANCE) {
            touch();
        }
        if (recheck && leader != null && now != null && hosts.containsKey(leader) && now.song().isSameAs(hosts.get(leader).song())) {
            recheck = false;
            follow();
        }
        tick();
    }

    synchronized void started(String problem) {
        if (leader == null || starting == null || "newer".equals(problem)) {
            return;
        }
        Song tried = starting;
        starting = null;
        if (problem == null) {
            recheck = true;
            return;
        }
        failed = tried;
        world.tell(switch (problem) {
            case "not-running" -> "Open Spotify first, then listen along." + (Places.isFlatpak() ? " The Flatpak of TeamSpeak also needs the permission to see it, see the guide of ts3jbridge." : "");
            case "not-found" -> "\"" + tried.label() + "\" was not found in your Spotify. The next song is tried again.";
            default -> "Spotify could not play \"" + tried.label() + "\": " + problem;
        });
        if (problem.equals("not-running")) {
            stopListening();
        }
    }

    synchronized void message(P from, String text) {
        Message m = Message.read(text, world.now()).orElse(null);
        if (m == null || world.blocks(from)) {
            return;
        }
        switch (m.kind()) {
            case ASK -> {
                if (isShown() && world.allows(from)) {
                    world.sendTo(from, Message.of(mine, world.now()));
                }
            }
            case STATE -> {
                if (!hosts.containsKey(from) && (hosts.size() >= MAX_HOSTS || !world.isHere(from))) {
                    return;
                }
                hosts.put(from, m.playback());
                if (from.equals(leader)) {
                    follow();
                }
            }
            case OFF -> forget(from, " stopped sharing.");
            case JOIN -> {
                if (sharing && world.isHere(from) && world.allows(from) && listeners.add(from)) {
                    world.tell(world.name(from) + " listens along with you.");
                    world.sendTo(from, mine == null ? Message.of(Message.Kind.OFF) : Message.of(mine, world.now()));
                }
            }
            case LEAVE -> listeners.remove(from);
        }
    }

    /** About twice a second. */
    synchronized void tick() {
        long now = world.now();
        Object here = world.place();
        if (!java.util.Objects.equals(here, place)) {
            place = here;
            if (here != null) {
                world.sendToChannel(Message.of(Message.Kind.ASK));
                touch();
            }
        }
        for (P host : new ArrayList<>(hosts.keySet())) {
            if (!world.isHere(host)) {
                forget(host, " is not in your channel any more.");
            } else if (world.blocks(host)) {
                forget(host, " is blocked.");
            } else if (now - hosts.get(host).time() > GONE) {
                forget(host, " stopped sharing.");
            }
        }
        listeners.removeIf(l -> !world.isHere(l));
        listeners.stream().filter(l -> !world.allows(l)).toList().forEach(this::leaveOut); // blocked meanwhile
        if (!sharing || leader != null || here == null) {
            return;
        }
        boolean settled = changed && now - changedAt >= SETTLE && now - sentAt >= AT_MOST_EVERY;
        if (isShown() && settled && !mine.song().canBeStarted() && now - changedAt < 2500) {
            return; // the album's address comes a moment after the song
        }
        if (settled || told && now - sentAt >= REPEAT) {
            changed = false;
            if (isShown()) {
                sentAt = now;
                told = true;
                sendState(Message.of(mine, now));
            } else if (told) {
                sentAt = now;
                told = false;
                sendState(Message.of(Message.Kind.OFF));
            }
        }
    }

    private boolean isShown() {
        return sharing && leader == null && mine != null;
    }

    private void touch() {
        changed = true;
        changedAt = world.now();
    }

    private void stopSharing() {
        listeners.clear();
        if (told && world.place() != null) {
            sendState(Message.of(Message.Kind.OFF));
        }
        told = false;
    }

    private void forget(P host, String why) {
        if (hosts.remove(host) != null && host.equals(leader)) {
            world.tell(world.name(host) + why);
            stopListening();
        }
    }

    /** Brings my Spotify to where the leader is. */
    private void follow() {
        Player player = world.player();
        Playback wanted = hosts.get(leader);
        if (player == null || wanted == null) {
            return;
        }
        long now = world.now();
        if (starting != null && starting.isSameAs(wanted.song()) && now - startingSince < START_TAKES) {
            return; // on its way; what is left is done when it has started
        }
        if (mine != null && mine.song().isSameAs(wanted.song())) {
            starting = null;
            if (Math.abs(mine.positionAt(now) - wanted.positionAt(now)) > TOLERANCE) {
                player.seek(wanted.positionAt(now));
            }
            if (wanted.playing() != mine.playing()) {
                if (wanted.playing()) {
                    player.play();
                } else {
                    player.pause();
                }
            }
        } else if (world.canStart(wanted.song()) && !wanted.song().isSameAs(failed)) {
            starting = wanted.song();
            startingSince = now;
            player.start(wanted);
        }
    }

    // ---- for the display

    synchronized boolean isSharing() {
        return sharing;
    }

    synchronized Playback mine() {
        return mine;
    }

    synchronized P leader() {
        return leader;
    }

    synchronized Map<P, Playback> hosts() {
        return new LinkedHashMap<>(hosts);
    }

    synchronized List<P> listeners() {
        return new ArrayList<>(listeners);
    }

    synchronized boolean needsPlayer() {
        return sharing || leader != null;
    }
}
